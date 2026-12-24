package org.jenkinsci.plugins.proxmox;

import hudson.model.Computer;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.slaves.Cloud;
import hudson.slaves.JNLPLauncher;
import hudson.slaves.NodeProvisioner.PlannedNode;
import org.jenkinsci.plugins.cloudstats.CloudStatistics;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@WithJenkins
class ProxmoxDirectProvisioningTest {

    private final CountDownLatch firstCloneStarted = new CountDownLatch(1);
    private final CountDownLatch finishFirstClone = new CountDownLatch(1);
    private Executor executor = Computer.threadPoolForRemoting;
    private boolean failFirstClone;
    private ProxmoxCloud cloud;
    private ProxmoxTemplate template;
    private Cloud.CloudState linux;
    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        linux = new Cloud.CloudState(Label.get("linux"), 0);
        // Only the real agents are registered in Jenkins. No cloud or template test double is persisted.
        cloud = new ProxmoxCloud("direct") {
            private final AtomicInteger nextId = new AtomicInteger(500);

            @Override
            Executor provisioningExecutor() {
                return executor;
            }

            @Override
            ProvisioningReservation reserveProvision(ProxmoxTemplate template, TaskListener listener) {
                return new ProvisioningReservation(nextId.getAndIncrement(),
                        new ProxmoxTemplate.ProvisioningCandidate("pve1", 9000, "pve1"));
            }
        };
        template = new ProxmoxTemplate("worker", "pve1", 9000, "linux docker", 1) {
            @Override
            ProxmoxAgent provision(ProxmoxCloud owner, TaskListener listener, int vmId,
                                   ProvisioningActivity.Id id, ProvisioningCandidate candidate) throws Exception {
                if (vmId == 500) {
                    firstCloneStarted.countDown();
                    assertTrue(finishFirstClone.await(20, TimeUnit.SECONDS), "first clone never released");
                    if (failFirstClone) throw new IOException("clone failed");
                }
                ProxmoxAgent agent = new ProxmoxAgent("agent-" + vmId, "/home/jenkins", 1, Node.Mode.EXCLUSIVE,
                        getLabelString(), null, owner.name, getName(), candidate.targetNode(), vmId, 0, 0, id);
                agent.setLauncher(new JNLPLauncher());
                return agent;
            }
        };
        cloud.setTemplates(List.of(template));
    }

    @Test
    void manualLaunchCountsTowardTheCapButOperatorsCanExceedIt() throws Exception {
        cloud.setInstanceCap(1);
        assertQueueCapacityDuringClone(() -> cloud.doProvision("worker"), 0);
        assertEquals(1, cloud.getRunningAgentCount());

        cloud.doProvision("worker");
        assertEquals(2, cloud.getRunningAgentCount());
    }

    @Test
    void warmLaunchLeavesOnlyTheRemainingTemplateSlotForTheQueue() throws Exception {
        template.setInstanceCap(2);
        assertQueueCapacityDuringClone(() -> cloud.provisionForMinimum(template, 1), 1);
        assertEquals(1, cloud.getRunningAgentCount());
    }

    private void assertQueueCapacityDuringClone(Callable<?> directLaunch, int expected) throws Exception {
        var direct = Computer.threadPoolForRemoting.submit(directLaunch);
        try {
            assertTrue(firstCloneStarted.await(10, TimeUnit.SECONDS), "direct launch did not start");
            var plans = cloud.provision(linux, 2);
            try {
                assertEquals(expected, plans.size());
                for (PlannedNode plan : plans) {
                    plan.future.get(5, TimeUnit.SECONDS); // Queue clones must progress independently.
                }
            } finally {
                for (PlannedNode plan : plans) {
                    if (!plan.future.isDone()) plan.future.cancel(true);
                    plan.spent();
                }
            }
        } finally {
            finishFirstClone.countDown();
            direct.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void uncappedMinimumCountsACompletedQueueLaunchOnceAcrossRegistration() throws Exception {
        finishFirstClone.countDown();
        PlannedNode plan = cloud.provision(linux, 1).iterator().next();
        try {
            Node queued = plan.future.get(10, TimeUnit.SECONDS);
            assertEquals(0, cloud.getRunningAgentCount());
            assertEquals(1, cloud.provisionForMinimum(template, 2));
            assertEquals(0, cloud.provisionForMinimum(template, 2));

            // Jenkins adds the node before it calls spent(). It still represents one slot.
            j.jenkins.addNode(queued);
            assertEquals(1, cloud.provisionForMinimum(template, 3));
        } finally {
            plan.spent();
        }
        assertEquals(3, cloud.getRunningAgentCount());
        assertEquals(0, cloud.provisionForMinimum(template, 3));
    }

    @Test
    void concurrentLabelReviewSeesTheWholeBatchBeforeTheFirstSubmissionReturns() throws Exception {
        cloud.setInstanceCap(2);
        executor = Runnable::run;
        var docker = new Cloud.CloudState(Label.get("docker"), 0);
        var review = Computer.threadPoolForRemoting.submit(() -> cloud.provision(linux, 2));
        try {
            assertTrue(firstCloneStarted.await(10, TimeUnit.SECONDS));
            assertTrue(cloud.provision(docker, 1).isEmpty());
        } finally {
            finishFirstClone.countDown();
        }
        var planned = review.get(10, TimeUnit.SECONDS);
        assertEquals(2, planned.size());
        for (PlannedNode plan : planned) {
            plan.future.get(5, TimeUnit.SECONDS);
            plan.spent();
        }
    }

    @Test
    void cancellationBeforeStartReleasesTheSlotForAnotherLabel() throws Exception {
        cloud.setInstanceCap(1);
        var docker = new Cloud.CloudState(Label.get("docker"), 0);
        var queued = new ArrayList<Runnable>();
        executor = queued::add;
        PlannedNode plan = cloud.provision(linux, 1).iterator().next();
        assertTrue(cloud.provision(docker, 1).isEmpty());
        assertTrue(plan.future.cancel(false));

        // A cancelled item can remain in the executor queue indefinitely.
        PlannedNode replacement = cloud.provision(docker, 1).iterator().next();
        plan.spent();
        finishFirstClone.countDown();
        queued.get(0).run();
        assertEquals(1, firstCloneStarted.getCount());
        queued.get(1).run();
        assertEquals("agent-500", replacement.future.get(5, TimeUnit.SECONDS).getNodeName());
        replacement.spent();
    }

    @Test
    void cancellationWhileRunningHoldsTheSlotUntilTheWorkerExits() throws Exception {
        cloud.setInstanceCap(1);
        var queued = new ArrayList<Runnable>();
        executor = queued::add;
        PlannedNode plan = cloud.provision(linux, 1).iterator().next();
        var worker = Computer.threadPoolForRemoting.submit(queued.get(0));
        try {
            assertTrue(firstCloneStarted.await(10, TimeUnit.SECONDS));
            assertTrue(plan.future.cancel(false));
            plan.spent();
            assertTrue(cloud.isVmIdReserved(500));
            assertTrue(cloud.provision(linux, 1).isEmpty());
        } finally {
            finishFirstClone.countDown();
            worker.get(10, TimeUnit.SECONDS);
        }
        assertFalse(cloud.isVmIdReserved(500));
        executor = Runnable::run;
        assertEquals(1, cloud.provisionForMinimum(template, 1));
    }

    @Test
    void failedCloneReleasesBeforeSpentAndLateCallbacksLeaveTheRetryAlone() throws Exception {
        cloud.setInstanceCap(1);
        finishFirstClone.countDown();
        failFirstClone = true;
        executor = Runnable::run;
        PlannedNode failed = cloud.provision(linux, 1).iterator().next();
        var error = assertThrows(ExecutionException.class, () -> failed.future.get(5, TimeUnit.SECONDS));
        assertEquals("clone failed", error.getCause().getMessage());
        assertFalse(cloud.isVmIdReserved(500));

        PlannedNode retry = cloud.provision(linux, 1).iterator().next();
        assertEquals("agent-501", retry.future.get(5, TimeUnit.SECONDS).getNodeName());
        failed.spent();
        failed.spent();
        assertTrue(cloud.provision(linux, 1).isEmpty());
        retry.spent();
        assertFalse(cloud.isVmIdReserved(501));
    }

    private void rejectSecondSubmission() {
        finishFirstClone.countDown();
        cloud.setInstanceCap(2);
        AtomicInteger submissions = new AtomicInteger();
        executor = task -> {
            if (submissions.incrementAndGet() == 2) throw new RejectedExecutionException("pool full");
            task.run();
        };
    }

    @Test
    void rejectedQueueSubmissionPreservesAcceptedPlanAndReleasesOnlyRejectedSlot() throws Exception {
        rejectSecondSubmission();
        var accepted = cloud.provision(linux, 2);
        assertEquals(1, accepted.size());
        PlannedNode plan = accepted.iterator().next();
        assertEquals("agent-500", plan.future.get(5, TimeUnit.SECONDS).getNodeName());
        assertEquals(1, cloud.provisionForMinimum(template, 2));
        plan.spent();
        assertEquals(1, cloud.provisionForMinimum(template, 2));
    }

    @Test
    void rejectedWarmSubmissionRegistersAcceptedAgentAndLeavesASlotForRetry() {
        rejectSecondSubmission();
        assertEquals(1, cloud.provisionForMinimum(template, 2));
        assertEquals(1, cloud.provisionForMinimum(template, 2));
        assertEquals(2, cloud.getRunningAgentCount());
    }

    @Test
    void interruptedWarmWaitCancelsQueuedClonesAndRestoresInterruptAfterRecordingFailure() throws Exception {
        cloud.setInstanceCap(2);
        var queued = new LinkedBlockingQueue<Runnable>();
        executor = queued::add;
        var waiter = new AtomicReference<Thread>();
        var warm = Computer.threadPoolForRemoting.submit(() -> {
            waiter.set(Thread.currentThread());
            int added = cloud.provisionForMinimum(template, 2);
            assertTrue(Thread.currentThread().isInterrupted());
            return added;
        });
        try {
            Runnable first = queued.poll(10, TimeUnit.SECONDS);
            Runnable second = queued.poll(10, TimeUnit.SECONDS);
            assertNotNull(first);
            assertNotNull(second);
            waiter.get().interrupt();
            assertEquals(0, warm.get(10, TimeUnit.SECONDS));
            finishFirstClone.countDown();
            first.run();
            second.run();
            assertEquals(1, firstCloneStarted.getCount());
            var stats = j.jenkins.getRootDir().toPath().resolve(CloudStatistics.class.getName() + ".xml");
            assertTrue(Files.readString(stats).contains("InterruptedException"));
        } finally {
            warm.cancel(true);
        }
        executor = Runnable::run;
        assertEquals(2, cloud.provisionForMinimum(template, 2));
    }
}
