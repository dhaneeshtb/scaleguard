package com.scaleguard.server.system;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

public class SystemManager {
    private static final ObjectMapper mapper = new ObjectMapper();

    private static List<SystemProperty> properties = null;

    private static final Logger LOGGER
            = LoggerFactory.getLogger(SystemManager.class);


    public static ObjectMapper getMapper(){
        return mapper;
    }

    public static boolean isSystemMapped(String hostName) throws UnknownHostException, SocketException {
        try {
            InetAddress addr = InetAddress.getByName(hostName);
            String host = addr.getHostAddress();
            LOGGER.info("hostname {} resolved address {}", hostName, host);
            return pointsHere(hostName, host);
        }catch (Exception e){
            LOGGER.error("Failed to resolve hostname '{}'", hostName, e);
            return false;
        }
    }

    /** Public IPs proven to reach this server by {@link #reaches}: on cloud servers behind NAT no interface has them. */
    private static final java.util.Set<String> REACHED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Tokens of probes in flight, answered at {@value #PROBE_PATH}token. */
    private static final java.util.Set<String> PROBES = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public static final String PROBE_PATH = "/.well-known/scaleguard-probe/";

    /**
     * Whether {@code hostName}, resolving to {@code ip}, reaches this server: the IP is on one of its interfaces, or a
     * request to http://hostName/ comes back here. The second covers servers behind NAT (Oracle Cloud, AWS, GCP, home
     * routers), whose public IP is not on any interface; it is the same path Let's Encrypt's HTTP-01 check takes.
     */
    public static boolean pointsHere(String hostName, String ip) {
        if (ip == null) return false;
        if (readNetworks().contains(ip) || REACHED.contains(ip)) return true;
        if (reaches(hostName)) {
            REACHED.add(ip);
            LOGGER.info("{} ({}) reaches this server over HTTP: treating {} as this server's public IP", hostName, ip, ip);
            return true;
        }
        return false;
    }

    /** Answer for a probe request, or null when the token isn't one of ours. */
    public static String probeAnswer(String token) {
        return token != null && PROBES.contains(token) ? token : null;
    }

    static boolean reaches(String hostName) {
        String token = java.util.UUID.randomUUID().toString();
        PROBES.add(token);
        try {
            int port = Integer.parseInt(System.getProperty("port", "80"));
            java.net.URI uri = java.net.URI.create("http://" + hostName + (port == 80 ? "" : ":" + port) + PROBE_PATH + token);
            java.net.http.HttpClient c = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(4))
                    .followRedirects(java.net.http.HttpClient.Redirect.NEVER).build();
            java.net.http.HttpResponse<String> r = c.send(java.net.http.HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(6)).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200 && token.equals(r.body().trim());
        } catch (Exception e) {
            LOGGER.info("http://{}/ doesn't reach this server: {}", hostName, e.toString());
            return false;
        } finally {
            PROBES.remove(token);
        }
    }

    public static String getAddressIfMapped(String hostName) throws UnknownHostException, SocketException {
        InetAddress addr = InetAddress.getByName(hostName);
        String host = addr.getHostAddress();
        LOGGER.info("hostname {} resolved address {}",hostName,host);
        if(readNetworks().contains(host)){
            return host;
        }else{
            return null;
        }
    }

    private static List<String> networks;
    public static List<String> readNetworksCached() {
        if(networks==null||networks.isEmpty()){
            synchronized (SystemManager.class) {
                if(networks==null||networks.isEmpty()) {
                    networks = readNetworks();
                }
            }
        }
        return networks;
    }

    public static List<String> readNetworks() {
        try {
            List<NetworkInterface> interfaces = NetworkInterface.networkInterfaces().collect(Collectors.toList());
            List<String> publicIps = new ArrayList<>();

            for (NetworkInterface ni : interfaces) {
                ni.getInetAddresses().asIterator().forEachRemaining(inetAddress -> {
                    String ip = inetAddress.getHostAddress();
                    if (isPublicIp(inetAddress)) {
                        publicIps.add(ip);
                    }
                });
            }
            return publicIps;
        } catch (Exception e) {
            LOGGER.error("Failed to read network interfaces", e);
        }
        return List.of();
    }

    private static boolean isPublicIp(InetAddress address) {
        if (address.isLoopbackAddress() || address.isSiteLocalAddress() || address.isLinkLocalAddress()) {
            return false;  // Exclude local, private, and link-local IPs
        }
        return true;  // Accept only public addresses
    }
    public ArrayNode systemProperties() throws Exception {

                properties =   SystemPropertyDB.getInstance().readAll();

      // the AI keys, the alert channels' secrets and the CAPTCHA secret are encrypted, but still not for reading back
      return   mapper.valueToTree(properties.stream()
              .filter(p -> !java.util.Set.of(com.scaleguard.server.assistant.AssistantSettings.PROPERTY, "alerts.settings", "botcheck.captcha").contains(p.getName())).collect(Collectors.toList()));
    }

    public static Map<String,SystemProperty> readPropertyMap() throws Exception {
       return SystemPropertyDB.getInstance().readAll().stream().collect(Collectors.toMap(SystemProperty::getName, Function.identity()));
    }



    public List<SystemProperty> createProperty(List<SystemProperty> property) throws Exception {
        // Split new (no id) from existing BEFORE sanitize(), which assigns ids — otherwise new properties were
        // sent to edit() and never created.
        List<SystemProperty> uproperties= property.stream().filter(s->s.getId()!=null).collect(Collectors.toList());
        List<SystemProperty> cproperties= property.stream().filter(s->s.getId()==null).collect(Collectors.toList());
        if (cproperties.stream().anyMatch(s -> s.getName() == null || s.getName().isBlank())) {
            throw new IllegalArgumentException("A system property needs a name.");
        }
        SystemPropertyDB.getInstance().edit(uproperties.stream().map(this::sanitize).collect(Collectors.toList()));
        SystemPropertyDB.getInstance().create(cproperties.stream().map(this::sanitize).collect(Collectors.toList()));
        return property;
    }
    public SystemProperty sanitize(SystemProperty property)  {
        if(property.getId()!=null){
            property.setMts(property.getMts());
            property.setValue(property.getValue());
            property.setGroupname(property.getGroupname());
            return property;
        }else{
            property.setId(UUID.randomUUID().toString());
            return property;
        }

    }
}
