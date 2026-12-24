package org.jenkinsci.plugins.proxmox.api;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import hudson.util.Secret;
import org.jenkinsci.plugins.proxmox.api.model.*;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.IOException;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

public class ProxmoxClient {

    private static final Logger LOGGER = Logger.getLogger(ProxmoxClient.class.getName());
    private static final Gson GSON = new Gson();

    private final String apiUrl;
    private final String authHeader;
    private final HttpClient httpClient;

    public ProxmoxClient(String apiUrl, String tokenId, Secret tokenSecret, boolean ignoreSslErrors) {
        this.apiUrl = apiUrl.endsWith("/") ? apiUrl.substring(0, apiUrl.length() - 1) : apiUrl;
        this.authHeader = "PVEAPIToken=" + tokenId + "=" + tokenSecret.getPlainText();

        HttpClient.Builder builder = HttpClient.newBuilder();
        if (ignoreSslErrors) {
            builder.sslContext(createTrustAllSslContext());
        }
        this.httpClient = builder.build();
    }

    public String getVersion() {
        JsonObject data = get("/api2/json/version", JsonObject.class);
        return data.get("version").getAsString();
    }

    public List<ClusterNode> getNodes() {
        return get("/api2/json/nodes", new TypeToken<List<ClusterNode>>() {}.getType());
    }

    public List<ClusterStatusEntry> getClusterStatus() {
        return get("/api2/json/cluster/status",
                new TypeToken<List<ClusterStatusEntry>>() {}.getType());
    }

    public List<VirtualMachine> getVms(String node) {
        return get("/api2/json/nodes/" + node + "/qemu",
                new TypeToken<List<VirtualMachine>>() {}.getType());
    }

    public List<VirtualMachine> getTemplates(String node) {
        return getVms(node).stream().filter(VirtualMachine::isTemplate).collect(Collectors.toList());
    }

    public int getNextVmId() {
        return getNextVmId(0);
    }

    public int getNextVmId(int minId) {
        String defaultId = get("/api2/json/cluster/nextid", String.class);
        int id = Integer.parseInt(defaultId);
        if (minId <= 0 || id >= minId) {
            return id;
        }
        // Proxmox's ?vmid=N validates that exact ID, not "next >= N".
        // Search upward from minId for the first available ID.
        for (int candidate = minId; candidate < minId + 1000; candidate++) {
            try {
                String result = get("/api2/json/cluster/nextid?vmid=" + candidate, String.class);
                return Integer.parseInt(result);
            } catch (ProxmoxException e) {
                // ID is taken, try next
            }
        }
        throw new ProxmoxException("No available VM ID found in range " + minId + "-" + (minId + 999));
    }

    public String cloneVm(String node, int templateId, CloneOptions opts) {
        Map<String, String> params = new HashMap<>();
        params.put("newid", String.valueOf(opts.newVmId()));
        if (opts.name() != null) params.put("name", opts.name());
        if (opts.description() != null) params.put("description", opts.description());
        params.put("full", opts.full() ? "1" : "0");
        if (opts.storage() != null && !opts.storage().isBlank()) params.put("storage", opts.storage());
        if (opts.pool() != null && !opts.pool().isBlank()) params.put("pool", opts.pool());
        if (opts.target() != null && !opts.target().isBlank()) params.put("target", opts.target());

        return post("/api2/json/nodes/" + node + "/qemu/" + templateId + "/clone", params);
    }

    public void resizeVmDisk(String node, int vmId, String disk, int sizeGb) {
        Map<String, String> params = new HashMap<>();
        params.put("disk", disk);
        params.put("size", sizeGb + "G");
        put("/api2/json/nodes/" + node + "/qemu/" + vmId + "/resize", params);
    }

    public String configureVm(String node, int vmId, VmConfig config) {
        Map<String, String> params = new HashMap<>();
        if (config.cloneTags() != null) {
            if (config.cloneTags().isEmpty()) {
                params.put("delete", "tags");
            } else {
                params.put("tags", config.cloneTags());
            }
        }
        if (config.cores() != null && config.cores() > 0) params.put("cores", String.valueOf(config.cores()));
        if (config.memory() != null && config.memory() > 0) params.put("memory", String.valueOf(config.memory()));
        if (config.ciuser() != null) params.put("ciuser", config.ciuser());
        if (config.sshkeys() != null) params.put("sshkeys",
                URLEncoder.encode(config.sshkeys(), StandardCharsets.UTF_8).replace("+", "%20"));
        if (config.ipconfig0() != null) params.put("ipconfig0", config.ipconfig0());
        if (config.nameserver() != null) params.put("nameserver", config.nameserver());
        if (config.searchdomain() != null) params.put("searchdomain", config.searchdomain());

        return put("/api2/json/nodes/" + node + "/qemu/" + vmId + "/config", params);
    }

    /**
     * Point the VM's primary NIC ({@code net0}) at the given bridge, preserving the NIC model, MAC,
     * and every other {@code net0} option (firewall, VLAN tag, MTU, rate, ...). Reads the current
     * {@code net0}, swaps only its {@code bridge=} component, and writes it back. If the VM has no
     * {@code net0} the call is a no-op (logged at WARNING). Used to apply the template's
     * "Network Bridge" override after a clone, which otherwise inherits the template's bridge.
     */
    public void setNetworkBridge(String node, int vmId, String bridge) {
        JsonObject config = getVmConfig(node, vmId);
        if (!config.has("net0") || config.get("net0").isJsonNull()) {
            LOGGER.warning("VM " + vmId + " on node " + node
                    + " has no net0 device; cannot apply network bridge " + bridge);
            return;
        }
        String net0 = config.get("net0").getAsString();
        String updated = replaceBridge(net0, bridge);
        if (updated.equals(net0)) {
            return;
        }
        Map<String, String> params = new HashMap<>();
        params.put("net0", updated);
        put("/api2/json/nodes/" + node + "/qemu/" + vmId + "/config", params);
    }

    /**
     * Swap the {@code bridge=} component of a Proxmox {@code netN} value, leaving all other
     * components (the {@code model=MAC} pair, {@code firewall}, {@code tag}, {@code mtu}, ...) in
     * place and in their original order. A {@code netN} value looks like
     * {@code "virtio=BC:24:11:2A:3B:4C,bridge=vmbr0,firewall=1"}. If no {@code bridge=} component is
     * present one is appended. Package-private for unit testing.
     */
    static String replaceBridge(String net, String bridge) {
        String[] parts = net.split(",");
        boolean replaced = false;
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].startsWith("bridge=")) {
                parts[i] = "bridge=" + bridge;
                replaced = true;
            }
        }
        if (!replaced) {
            return net + ",bridge=" + bridge;
        }
        return String.join(",", parts);
    }

    public String startVm(String node, int vmId) {
        return post("/api2/json/nodes/" + node + "/qemu/" + vmId + "/status/start", Map.of());
    }

    public String stopVm(String node, int vmId) {
        return post("/api2/json/nodes/" + node + "/qemu/" + vmId + "/status/stop", Map.of());
    }

    public String shutdownVm(String node, int vmId, int timeout) {
        return post("/api2/json/nodes/" + node + "/qemu/" + vmId + "/status/shutdown",
                Map.of("timeout", String.valueOf(timeout)));
    }

    /** Preserve the original API, where purging also requested a scan for unreferenced disks. */
    public String destroyVm(String node, int vmId, boolean purge) {
        return destroyVm(node, vmId, purge, purge);
    }

    public String destroyVm(String node, int vmId, boolean purge, boolean destroyUnreferencedDisks) {
        String path = "/api2/json/nodes/" + node + "/qemu/" + vmId;
        if (purge) {
            path += "?purge=1";
        }
        if (destroyUnreferencedDisks) {
            path += (purge ? "&" : "?") + "destroy-unreferenced-disks=1";
        }
        return delete(path);
    }

    public VirtualMachine getVmStatus(String node, int vmId) {
        return get("/api2/json/nodes/" + node + "/qemu/" + vmId + "/status/current", VirtualMachine.class);
    }

    public JsonObject getVmConfig(String node, int vmId) {
        return get("/api2/json/nodes/" + node + "/qemu/" + vmId + "/config", JsonObject.class);
    }

    /**
     * Creation time of a VM in unix seconds, read from the {@code ctime} component of the config's
     * {@code meta} property. Returns -1 when the VM predates the property (PVE &lt; 7.1) or was
     * restored from a backup that lost it.
     */
    public long getVmCreationTime(String node, int vmId) {
        JsonObject config = getVmConfig(node, vmId);
        if (!config.has("meta") || config.get("meta").isJsonNull()) {
            return -1;
        }
        return parseCtimeFromMeta(config.get("meta").getAsString());
    }

    /**
     * Extract {@code ctime} from a {@code meta} value like {@code "creation-qemu=9.0.2,ctime=1700000000"}.
     * Returns -1 when absent or malformed. Package-private for unit testing.
     */
    static long parseCtimeFromMeta(String meta) {
        for (String part : meta.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("ctime=")) {
                try {
                    return Long.parseLong(trimmed.substring("ctime=".length()));
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    public List<NetworkInterface> getVmNetworkInterfaces(String node, int vmId) {
        JsonObject data = get(
                "/api2/json/nodes/" + node + "/qemu/" + vmId + "/agent/network-get-interfaces",
                JsonObject.class);
        return GSON.fromJson(data.get("result"), new TypeToken<List<NetworkInterface>>() {}.getType());
    }

    public List<StoragePool> getStoragePools(String node) {
        return get("/api2/json/nodes/" + node + "/storage", new TypeToken<List<StoragePool>>() {}.getType());
    }

    public List<NetworkDevice> getNetworkDevices(String node) {
        return get("/api2/json/nodes/" + node + "/network", new TypeToken<List<NetworkDevice>>() {}.getType());
    }

    /** Guest bridge choices for this node, including applied SDN VNets visible to the token. */
    public List<NetworkDevice> getNetworkBridges(String node) {
        return get("/api2/json/nodes/" + node + "/network?type=any_bridge",
                new TypeToken<List<NetworkDevice>>() {}.getType());
    }

    public List<ResourcePool> getPools() {
        return get("/api2/json/pools", new TypeToken<List<ResourcePool>>() {}.getType());
    }

    public TaskStatus getTaskStatus(String node, String upid) {
        return get("/api2/json/nodes/" + node + "/tasks/" + URLEncoder.encode(upid, StandardCharsets.UTF_8) + "/status",
                TaskStatus.class);
    }

    public void waitForTask(String node, String upid, int timeoutSeconds) {
        long deadline = System.currentTimeMillis() + (long) timeoutSeconds * 1000;
        long sleepMs = 1000;

        while (System.currentTimeMillis() < deadline) {
            TaskStatus status = getTaskStatus(node, upid);
            if (!status.isRunning()) {
                if (status.isSuccessful()) {
                    return;
                }
                throw new ProxmoxTaskFailedException(upid, status.exitstatus());
            }

            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ProxmoxException("Interrupted while waiting for task " + upid, e);
            }
            sleepMs = Math.min(sleepMs * 2, 5000);
        }

        throw new ProxmoxTimeoutException("Task " + upid + " did not complete within " + timeoutSeconds + " seconds");
    }

    private <T> T get(String path, Type type) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl + path))
                .header("Authorization", authHeader)
                .GET()
                .build();
        return execute(request, type);
    }

    private String post(String path, Map<String, String> params) {
        String body = params.entrySet().stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl + path))
                .header("Authorization", authHeader)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return execute(request, String.class);
    }

    private String put(String path, Map<String, String> params) {
        String body = params.entrySet().stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl + path))
                .header("Authorization", authHeader)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return execute(request, String.class);
    }

    private String delete(String path) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl + path))
                .header("Authorization", authHeader)
                .DELETE()
                .build();
        return execute(request, String.class);
    }

    @SuppressWarnings("unchecked")
    private <T> T execute(HttpRequest request, Type type) {
        try {
            LOGGER.fine(() -> request.method() + " " + request.uri());
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            int status = response.statusCode();
            if (status == 401) {
                throw new ProxmoxAuthenticationException(
                        "Authentication failed (" + status + "): " + response.body());
            }
            if (status == 403) {
                throw new ProxmoxAuthorizationException(
                        "Permission denied (" + status + "): " + response.body());
            }
            if (status == 404) {
                throw new ProxmoxResourceNotFoundException(
                        "Resource not found: " + request.uri());
            }
            if (status < 200 || status >= 300) {
                throw new ProxmoxException(
                        "Proxmox API error (" + status + "): " + response.body());
            }

            JsonObject envelope = GSON.fromJson(response.body(), JsonObject.class);
            if (envelope == null || !envelope.has("data")) {
                throw new ProxmoxException("Unexpected response format: " + response.body());
            }

            JsonElement data = envelope.get("data");

            if (type == String.class) {
                return data.isJsonPrimitive() ? (T) data.getAsString() : (T) data.toString();
            }
            return GSON.fromJson(data, type);

        } catch (IOException e) {
            throw new ProxmoxException("Failed to communicate with Proxmox API at " + apiUrl, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProxmoxException("Request interrupted", e);
        }
    }

    // Reachable only when the admin enables ignoreSslErrors (default false) on the ADMINISTER-gated cloud
    // config page. The extended trust manager is essential: JSSE wraps a legacy X509TrustManager with
    // AbstractTrustManagerWrapper, which performs its own hostname check. This manager is applied to this one
    // HttpClient, never the JVM-global default (no HttpsURLConnection.setDefault*). Both conditions the rule
    // asks for are met; false positive.
    @SuppressWarnings("lgtm[jenkins/unsafe-calls]")
    private static SSLContext createTrustAllSslContext() {
        try {
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[]{createTrustAllTrustManager()}, null);
            return sslContext;
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            throw new ProxmoxException("Failed to create trust-all SSL context", e);
        }
    }

    @SuppressWarnings("lgtm[jenkins/unsafe-calls]")
    static X509ExtendedTrustManager createTrustAllTrustManager() {
        return new X509ExtendedTrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {}

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
    }
}
