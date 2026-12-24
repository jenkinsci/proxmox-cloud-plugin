package org.jenkinsci.plugins.proxmox;

import hudson.BulkChange;
import hudson.model.Computer;
import hudson.model.Label;
import hudson.model.LoadStatistics;
import hudson.model.Node;
import hudson.model.Queue;
import hudson.model.TaskListener;
import hudson.model.queue.CauseOfBlockage;
import hudson.model.queue.SubTask;
import hudson.slaves.Cloud;
import hudson.slaves.CloudProvisioningListener;
import hudson.slaves.DumbSlave;
import hudson.slaves.JNLPLauncher;
import hudson.slaves.NodeProvisioner;
import hudson.slaves.NodeProvisioner.PlannedNode;
import hudson.slaves.SlaveComputer;
import org.jenkinsci.plugins.cloudstats.CloudStatistics;
import org.jenkinsci.plugins.cloudstats.TrackedPlannedNode;
import org.jenkinsci.plugins.proxmox.api.ProxmoxException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestBuilder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@WithJenkins
class NoDelayProvisionerStrategyTest {
    private JenkinsRule j;
    private Label linux;
    private final Events events = new Events();

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        linux = Label.get("linux");
        CloudProvisioningListener.all().add(events);
    }

    @AfterEach
    void tearDown() {
        CloudProvisioningListener.all().remove(events);
    }

    private record Request(String cloud, int additional, int demand) {}

    private static class Events extends CloudProvisioningListener {
        final List<Request> requests = new ArrayList<>();
        final List<List<PlannedNode>> starts = new ArrayList<>();
        final List<PlannedNode> failures = new ArrayList<>();

        @Override public CauseOfBlockage canProvision(Cloud cloud, Cloud.CloudState state, int demand) {
            requests.add(new Request(cloud.name, state.getAdditionalPlannedCapacity(), demand));
            return null;
        }

        @Override public void onStarted(Cloud cloud, Label label, Collection<PlannedNode> plans) {
            starts.add(List.copyOf(plans));
        }

        @Override public void onFailure(PlannedNode plan, Throwable failure) {
            failures.add(plan);
        }
    }

    // Exercise the real strategy chain and pending list without waiting for the periodic timer.
    // Start with a smoothed idle executor, as in a pool which has just become busy.
    private static final class Review extends LoadStatistics {
        final NodeProvisioner provisioner;
        final List<Computer> computers = new ArrayList<>();
        int queued;

        Review(Label label) {
            super(1, 0);
            provisioner = new NodeProvisioner(label, this);
        }

        @Override public LoadStatisticsSnapshot computeSnapshot() {
            var builder = LoadStatisticsSnapshot.builder().withQueueLength(queued);
            computers.forEach(builder::with);
            return builder.build();
        }

        @Override protected Iterable<Node> getNodes() { return List.of(); }
        @Override protected boolean matches(Queue.Item item, SubTask task) { return false; }

        List<PlannedNode> run(int queueLength) throws Exception {
            queued = queueLength;
            var update = NodeProvisioner.class.getDeclaredMethod("update");
            update.setAccessible(true);
            update.invoke(provisioner);
            return provisioner.getPendingLaunches();
        }
    }

    // Use the plugin's own template selection, cap checks, tracked futures and failure handling.
    // Hold submissions until the test deliberately runs a worker.
    private static class Pool extends ProxmoxCloud {
        final List<Runnable> workers = new ArrayList<>();

        Pool(String name, String labels, int executors) {
            super(name);
            setTemplates(List.of(new ProxmoxTemplate("worker", "pve1", 9000, labels, executors)));
        }

        Pool enabled() {
            setNoDelayProvisioning("true");
            return this;
        }

        @Override Executor provisioningExecutor() { return workers::add; }

        @Override ProvisioningReservation reserveProvision(ProxmoxTemplate template, TaskListener listener) {
            throw new ProxmoxException("Placement failed");
        }
    }

    private void install(Cloud... clouds) throws Exception {
        // Keep test-only clouds out of the persistent configuration.
        try (BulkChange ignored = new BulkChange(j.jenkins)) {
            j.jenkins.clouds.replaceBy(List.of(clouds));
        }
    }

    @Test
    void firstReviewAfterLastIdleExecutorBecomesBusyPlansBothBranchesOnce() throws Exception {
        j.jenkins.setNumExecutors(1);
        j.jenkins.setLabelString("linux");
        var pool = new Pool("agents", "linux", 1);
        pool.setInstanceCap(4);
        install(pool);
        Review review = new Review(linux);
        review.computers.add(j.jenkins.toComputer());
        assertEquals(1, review.computeSnapshot().getAvailableExecutors());
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var job = j.createFreeStyleProject();
        job.setAssignedLabel(linux);
        job.getBuildersList().add(TestBuilder.of((build, launcher, listener) -> {
            started.countDown();
            assertTrue(finish.await(30, TimeUnit.SECONDS));
        }));
        var build = job.scheduleBuild2(0);
        try {
            assertTrue(started.await(15, TimeUnit.SECONDS));
            assertEquals(1, review.computeSnapshot().getBusyExecutors());
            assertTrue(review.run(2).isEmpty(), "standard smoothing should still see idle capacity");
            pool.setNoDelayProvisioning("true");
            var first = review.run(2);
            assertEquals(2, first.size());
            assertEquals(first, review.run(2));
            assertEquals(2, pool.workers.size());
            assertEquals(List.of(first), events.starts);
            for (var node : first) {
                var plan = assertInstanceOf(TrackedPlannedNode.class, node);
                assertEquals(1, plan.numExecutors);
                assertEquals("agents", plan.getId().getCloudName());
                assertNotNull(CloudStatistics.get().getActivityFor(plan.getId()));
            }
        } finally {
            finish.countDown();
            j.assertBuildStatusSuccess(build.get(15, TimeUnit.SECONDS));
        }
    }

    @Test
    void countsReadyConnectingAndPendingExecutorsOnEveryReview() throws Exception {
        var pool = new Pool("agents", "linux", 2).enabled();
        install(pool);
        Review review = new Review(linux);
        review.computers.add(j.jenkins.toComputer());
        int ready = review.computeSnapshot().getAvailableExecutors();
        assertTrue(ready > 0);
        var connecting = new DumbSlave("connecting", "/home/jenkins", new JNLPLauncher());
        connecting.setNumExecutors(2);
        review.computers.add(new SlaveComputer(connecting) {
            @Override public boolean isConnecting() { return true; }
        });
        assertEquals(2, review.computeSnapshot().getConnectingExecutors());
        assertTrue(review.run(0).isEmpty());
        assertTrue(review.run(ready).isEmpty());
        assertTrue(review.run(ready + 2).isEmpty());
        assertTrue(events.requests.isEmpty());

        var first = review.run(ready + 3);
        assertEquals(1, first.size());
        assertEquals(first, review.run(ready + 4));
        assertEquals(2, review.run(ready + 5).size());
        assertEquals(List.of(new Request("agents", 0, 1), new Request("agents", 0, 1)), events.requests);
    }

    @Test
    void recordsActualExecutorCapacityBeforeAskingTheNextCloud() throws Exception {
        var first = new Pool("first", "linux", 2).enabled();
        first.setInstanceCap(1);
        var second = new Pool("second", "linux", 3).enabled();
        second.getTemplates().get(0).setInstanceCap(1);
        install(first, second);
        Review review = new Review(linux);
        var batch = review.run(5);
        assertEquals(List.of(2, 3), batch.stream().map(n -> n.numExecutors).toList());
        assertEquals(List.of(new Request("first", 0, 5), new Request("second", 2, 3)), events.requests);
        assertEquals(List.of(List.of(batch.get(0)), List.of(batch.get(1))), events.starts);
        assertEquals(batch, review.run(6), "neither cap has room for another pending VM");
        assertEquals(2, events.starts.size(), "empty batches do not start activities");
    }

    @Test
    void retriesFailedWorkerOnceAfterJenkinsReportsFailure() throws Exception {
        var pool = new Pool("agents", "linux", 1).enabled();
        pool.setInstanceCap(1);
        install(pool);
        Review review = new Review(linux);
        var original = review.run(1).get(0);
        pool.workers.get(0).run();
        var retry = review.run(1);
        assertEquals(List.of(original), events.failures);
        assertEquals(1, retry.size());
        assertNotSame(original, retry.get(0));
        assertEquals(retry, review.run(1));
        assertEquals(2, events.starts.size());
    }

    @Test
    void immediatelyFailedFutureContributesNoCapacityToTheNextCloud() throws Exception {
        var first = new Pool("first", "linux", 2) {
            @Override Executor provisioningExecutor() { return Runnable::run; }
        }.enabled();
        var second = new Pool("second", "linux", 1).enabled();
        install(first, second);
        var review = new Review(linux);
        var batch = review.run(2);
        assertEquals(3, batch.size());
        assertEquals(List.of(new Request("first", 0, 2), new Request("second", 0, 2)), events.requests);
        assertEquals(batch.subList(1, 3), review.run(2));
        assertEquals(List.of(batch.get(0)), events.failures);
    }

    @Test
    void preservesProviderOrderAndLeavesUnrelatedLabelsToJenkins() throws Exception {
        var earlier = new Pool("standard", "linux windows", 1);
        var optedIn = new Pool("fast", "linux", 1).enabled();
        install(earlier, optedIn);
        // The standard strategy on a cold start provisions just one when the queue average is zero.
        assertEquals(1, new Review(linux).run(3).size());
        assertEquals(1, new Review(Label.get("windows")).run(3).size());
        assertEquals(2, earlier.workers.size());
        assertTrue(optedIn.workers.isEmpty());
        // The standard strategy can also poll the next provider with zero remaining demand.
        assertEquals(List.of(new Request("standard", 0, 1), new Request("standard", 0, 1)),
                events.requests.stream().filter(r -> r.demand() > 0).toList());
    }

    @Test
    void skipsUnrelatedProvidersAndUsesNormalModeForUnlabelledWork() throws Exception {
        var unrelated = new Cloud("external") {
            @Override public boolean canProvision(CloudState state) { return state.getLabel() != null; }
        };
        var exclusive = new Pool("exclusive", "linux", 1).enabled();
        var normal = new Pool("normal", "linux", 1).enabled();
        normal.getTemplates().get(0).setMode(Node.Mode.NORMAL);
        install(unrelated, exclusive, normal);
        assertEquals(2, new Review(null).run(2).size());
        assertTrue(exclusive.workers.isEmpty());
        assertEquals(2, normal.workers.size());
        assertEquals(List.of(new Request("normal", 0, 2)), events.requests);
    }

    @Test
    void vetoAndListenerExceptionsDoNotLoseOtherCloudsOrAcceptedPlans() throws Exception {
        var blocked = new Pool("blocked", "linux", 1).enabled();
        var unknown = new Pool("unknown", "linux", 1).enabled();
        var allowed = new Pool("allowed", "linux", 1).enabled();
        install(blocked, unknown, allowed);
        var policy = new CloudProvisioningListener() {
            @Override public CauseOfBlockage canProvision(Cloud cloud, Cloud.CloudState state, int demand) {
                return switch (cloud.name) {
                    case "blocked" -> new CauseOfBlockage.BecauseLabelIsBusy(state.getLabel());
                    case "unknown" -> throw new IllegalStateException("policy unavailable");
                    default -> null;
                };
            }

            @Override public void onStarted(Cloud cloud, Label label, Collection<PlannedNode> plans) {
                throw new IllegalStateException("start observer failed");
            }
        };
        CloudProvisioningListener.all().add(policy);
        try {
            var review = new Review(linux);
            var batch = review.run(2);
            assertEquals(2, batch.size());
            assertTrue(blocked.workers.isEmpty());
            assertTrue(unknown.workers.isEmpty());
            assertEquals(2, allowed.workers.size());
            assertEquals(batch, review.run(2));
            assertEquals(List.of(batch), events.starts);
        } finally {
            CloudProvisioningListener.all().remove(policy);
        }
    }

    @Test
    void partialCapacityReachesLaterStrategiesButCoveredDemandDoesNot() throws Exception {
        var pool = new Pool("one", "linux", 1).enabled();
        pool.setInstanceCap(1);
        install(pool);
        List<Integer> remaining = new ArrayList<>();
        var observer = new NodeProvisioner.Strategy() {
            @Override public NodeProvisioner.StrategyDecision apply(NodeProvisioner.StrategyState state) {
                remaining.add(state.getSnapshot().getQueueLength() - state.getPlannedCapacitySnapshot()
                        - state.getAdditionalPlannedCapacity());
                return NodeProvisioner.StrategyDecision.CONSULT_REMAINING_STRATEGIES;
            }
        };
        var strategies = j.jenkins.getExtensionList(NodeProvisioner.Strategy.class);
        strategies.add(observer);
        try {
            var review = new Review(linux);
            var batch = review.run(3);
            assertEquals(1, batch.size());
            assertEquals(List.of(2), remaining);
            assertEquals(batch, review.run(1));
            assertEquals(List.of(2), remaining);
        } finally {
            strategies.remove(observer);
        }
    }

    @Test
    void fullCloudDoesNotBlockNextOptedInCloud() throws Exception {
        var full = new Pool("full", "linux", 1) {
            @Override public int getRunningAgentCount() { return 1; }
        }.enabled();
        full.setInstanceCap(1);
        var next = new Pool("next", "linux", 1).enabled();
        install(full, next);
        assertEquals(2, new Review(linux).run(2).size());
        assertEquals(List.of(new Request("next", 0, 2)), events.requests);
    }
}
