package com.scaleguard.server.http.router;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

public class RouteTable {

  // Read on every request by the I/O threads, written by the admin API and cluster reloads: copy-on-write.
  private volatile List<SourceSystem> sourceSystsems = new CopyOnWriteArrayList<>();
  private final Map<String,TargetSystem> targetSystemMap = new ConcurrentHashMap<>();
  private final List<HostGroup> hostGroups = new CopyOnWriteArrayList<>();
  static SystemLoader loader =new DBSystemLoader();

  public static SystemLoader getLoader() {
    return loader;
  }

  public static void setLoader(SystemLoader loader) {
    RouteTable.loader = loader;
  }

  private static RouteTable routeTable;
  public static synchronized RouteTable getInstance(){
    if(routeTable==null){
      routeTable = new RouteTable();
    }
    return routeTable;
  }

  private RouteTable(){
    load();
  }

  public void load(){
    hostGroups.clear();
    sourceSystsems.clear();
    targetSystemMap.clear();
    hostGroups.addAll(loader.loadHostGroups());
    hostGroups.forEach(s->{
      if(s.getId()==null){
        s.setId(UUID.randomUUID().toString());
      }
    });
    new HostGroupWatcher(hostGroups).start();
    sourceSystsems.addAll(loader.loadSources());
    loader.loadTargets(hostGroups).forEach(s->targetSystemMap.put(s.getGroupId(),s));
    remapSourceSystems();
  }

  /**
   * Re-reads routes, targets and backends from the database after another cluster node changed them.
   * Backends that still exist keep their identity — and with it their health state, passive-health ejections and
   * open-connection counts; only their configuration is refreshed. Requests in flight finish on the old objects.
   */
  public synchronized void reload(){
    List<HostGroup> freshHosts = loader.loadHostGroups();
    List<SourceSystem> freshSources = loader.loadSources();
    if (freshHosts == null || freshSources == null) {
      throw new IllegalStateException("could not read routes from the database; keeping the current configuration");
    }
    Map<String,HostGroup> current = new HashMap<>();
    hostGroups.forEach(h -> { if (h.getId() != null) current.put(h.getId(), h); });
    List<HostGroup> merged = new ArrayList<>();
    for (HostGroup f : freshHosts) {
      if (f.getId() == null) f.setId(UUID.randomUUID().toString());
      HostGroup cur = current.get(f.getId());
      if (cur != null) {
        if (!cur.isActive() && f.isActive()) cur.markBack();
        copyConfig(f, cur);
        merged.add(cur);
      } else {
        merged.add(f);
      }
    }
    List<TargetSystem> freshTargets = loader.loadTargets(merged);
    if (freshTargets == null) {
      throw new IllegalStateException("could not read targets from the database; keeping the current configuration");
    }
    Set<HostGroup> keep = Collections.newSetFromMap(new IdentityHashMap<>());
    keep.addAll(merged);
    hostGroups.removeIf(h -> !keep.contains(h));
    for (HostGroup h : merged) {
      if (hostGroups.stream().noneMatch(x -> x == h)) hostGroups.add(h);
    }
    Map<String,TargetSystem> tm = new HashMap<>();
    freshTargets.forEach(t -> tm.put(t.getGroupId(), t));
    targetSystemMap.putAll(tm);
    targetSystemMap.keySet().retainAll(tm.keySet());
    freshSources.forEach(src -> src.setTargetSystem(tm.get(src.getTarget())));
    sourceSystsems = new CopyOnWriteArrayList<>(freshSources);
  }

  /** Copies persisted settings from a freshly loaded backend onto the live one, leaving runtime state alone. */
  private static void copyConfig(HostGroup from, HostGroup to){
    for (java.lang.reflect.Field f : HostGroup.class.getDeclaredFields()) {
      int mod = f.getModifiers();
      if (java.lang.reflect.Modifier.isStatic(mod) || java.lang.reflect.Modifier.isFinal(mod)
              || java.lang.reflect.Modifier.isTransient(mod)) continue;
      f.setAccessible(true);
      try {
        f.set(to, f.get(from));
      } catch (IllegalAccessException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  public void deleteSource(String id){
    sourceSystsems.removeIf(st -> st.getId().equalsIgnoreCase(id));
  }
  public void deleteHost(String id){
    hostGroups.removeIf(st -> st.getId().equalsIgnoreCase(id));
    // targets keep their own list: without this a removed server went on getting requests until a restart
    targetSystemMap.values().forEach(t -> {
      if (t.getHostGroups() != null)
        t.setHostGroups(t.getHostGroups().stream().filter(h -> !id.equalsIgnoreCase(h.getId())).collect(java.util.stream.Collectors.toList()));
    });
  }

  public void deleteTarget(String id){
    targetSystemMap.entrySet().removeIf(st -> st.getValue().getId().equalsIgnoreCase(id));
  }

  public void remapSourceSystems(){
    Map<String,TargetSystem> targetMap =  getTargetSystems();
    getSourceSystsems().forEach(s-> s.setTargetSystem(targetMap.get(s.getTarget())));

  }


  public void add(SourceSystem source){
    if(sourceSystsems.stream().anyMatch(s->isMatched(source,s))){
      throw new RuntimeException("Route already exists");
    }
    sourceSystsems.add(source);
  }

  private boolean isMatchedSpecific(SourceSystem source, SourceSystem s) {
    String incomingSP = source.getHost();
    if(!incomingSP.contains(":")){
      incomingSP = source.getHost()+ ":"+source.getPort();
    }
    String incomingSPMatch = s.getHost();
    if(!incomingSPMatch.contains(":")){
      incomingSPMatch = s.getHost()+ ":"+s.getPort();
    }

    if(incomingSP.equalsIgnoreCase(incomingSPMatch)){
      if(s.getBasePath().equalsIgnoreCase(source.getBasePath())){
        if(s.getKeyLookupMap()!=null && !s.getKeyLookupMap().isEmpty()){
          return isIntersectMaps(source.getKeyLookupMap(),s.getKeyLookupMap());
        }else return false;
      }else if(source.getBasePath().startsWith(s.getBasePath())){
        if(s.getKeyLookupMap()!=null && !s.getKeyLookupMap().isEmpty()){
          return isIntersectMaps(source.getKeyLookupMap(),s.getKeyLookupMap());
        }else return false;
      }
    }
    return false;
  }

  private static boolean isIntersectMaps(Map<String,List<String>> sm,Map<String,List<String>> rm){
    if(rm!=null && sm!=null){
      return rm.entrySet().stream().anyMatch((entry) ->

              entry.getValue().stream().filter(s->sm.containsKey(entry.getKey()) && sm.get(entry.getKey()).contains(s))
                      .distinct().findAny().isPresent()
      );
    }else{
      return false;
    }
  }

  private boolean isMatched(SourceSystem source, SourceSystem s) {

    String incomingSP = source.getHost();
    if(!incomingSP.contains(":")){
      incomingSP = source.getHost()+ ":"+source.getPort();
    }
    String incomingSPMatch = s.getHost();
    if(!incomingSPMatch.contains(":")){
      incomingSPMatch = s.getHost()+ ":"+s.getPort();
    }

    if(incomingSP.equalsIgnoreCase(incomingSPMatch)){
      if(s.getBasePath().equalsIgnoreCase(source.getBasePath())){
        if(s.getKeyLookupMap()!=null && !s.getKeyLookupMap().isEmpty()){
          return isIntersectMaps(source.getKeyLookupMap(),s.getKeyLookupMap());
        }else return true;
      }else if(source.getBasePath().startsWith(s.getBasePath())){
        if(s.getKeyLookupMap()!=null && !s.getKeyLookupMap().isEmpty()){
            return isIntersectMaps(source.getKeyLookupMap(),s.getKeyLookupMap());
        }else return true;
      }
    }
    return false;
  }

  private boolean isMatchingHost(SourceSystem source, String host,int port){
    String incomingSP = source.getHost();
    if(!incomingSP.contains(":")){
      incomingSP = source.getHost()+ ":"+source.getPort();
    }
    return incomingSP.equalsIgnoreCase(host+":"+port);
  }

  public SourceSystem find(SourceSystem source){
    return sourceSystsems.stream().filter(s->isMatched(source,s)).findFirst().orElse(null);
  }

  public SourceSystem findMatchingSourceHost(String host,int port){

    return sourceSystsems.stream().filter(s->isMatchingHost(s,host,port)).findFirst().orElse(null);
  }

  public RouteTarget findTarget(SourceSystem source){
    return findTarget(source.getHost(), source.getPort(), source.getBasePath(), source.getKeyLookupMap());
  }

  /** Hot path (every request): plain loops, no streams, no per-route string building, no allocation until a match. */
  public RouteTarget findTarget(String inHost, String inPort, String inPath, Map<String, List<String>> requestKeys){
    List<SourceSystem> routes = sourceSystsems;
    // with many routes, only those of the request's host are looked at; the result is the one the whole list would give
    List<SourceSystem> ofHost = routes.size() < INDEX_FROM || inHost == null ? routes : ofHost(routes, inHost);
    SourceSystem ss = match(ofHost, inHost, inPort, inPath, requestKeys);
    if (ss == null && ofHost != routes) ss = match(routes, inHost, inPort, inPath, requestKeys);   // the index may lag a change by a moment: the list has the last word
    if(ss!=null && ss.getTarget()!=null && !ss.getTarget().isEmpty()){
      TargetSystem ts =  targetSystemMap.get(ss.getTarget());
      return new RouteTarget(ss,ts);
    }
    return null;
  }

  static SourceSystem match(List<SourceSystem> routes, String inHost, String inPort, String inPath, Map<String, List<String>> requestKeys) {
    SourceSystem fallback = null;
    for (SourceSystem s : routes) {
      if (!sameHostPort(inHost, inPort, s.getHost(), s.getPort())) continue;
      String base = s.getBasePath();
      if (base == null || inPath == null) continue;
      if (!(base.equalsIgnoreCase(inPath) || inPath.startsWith(base))) continue;
      Map<String, List<String>> keys = s.getKeyLookupMap();
      if (keys != null && !keys.isEmpty()) {
        if (isIntersectMaps(requestKeys, keys)) return s;
      } else if (fallback == null) {
        fallback = s;
      }
    }
    return fallback;
  }

  /** From this many routes on, requests find their route through an index by host name instead of going through them all. */
  static final int INDEX_FROM = 24;

  /** Routes by host name (lower case, no port), each list in the order of the route list. Rebuilt when the list changes, and at least every second. */
  private record HostIndex(List<SourceSystem> of, int size, long builtNanos, Map<String, List<SourceSystem>> byHost) {}

  private volatile HostIndex hostIndex;

  /** A host as the index knows it: without ":port", lower case. No new string for the usual "example.com". */
  static String hostKey(String host) {
    int colon = host.indexOf(':');
    String h = colon < 0 ? host : host.substring(0, colon);
    for (int i = 0, n = h.length(); i < n; i++) {
      char c = h.charAt(i);
      if (c >= 'A' && c <= 'Z') return h.toLowerCase(java.util.Locale.ROOT);
    }
    return h;
  }

  static Map<String, List<SourceSystem>> byHost(List<SourceSystem> routes) {
    Map<String, List<SourceSystem>> m = new HashMap<>();
    for (SourceSystem s : routes) if (s.getHost() != null) m.computeIfAbsent(hostKey(s.getHost()), k -> new ArrayList<>()).add(s);
    return m;
  }

  private List<SourceSystem> ofHost(List<SourceSystem> routes, String inHost) {
    HostIndex ix = hostIndex;
    long now = System.nanoTime();
    if (ix == null || ix.of != routes || ix.size != routes.size() || now - ix.builtNanos > 1_000_000_000L) {
      hostIndex = ix = new HostIndex(routes, routes.size(), now, byHost(routes));
    }
    List<SourceSystem> l = ix.byHost.get(hostKey(inHost));
    return l == null ? List.of() : l;
  }

  /** The HTTPS route that wants http:// visitors of this host and path sent to it, or null. */
  public SourceSystem httpsRedirect(String hostHeader, String uri){
    for (SourceSystem s : sourceSystsems) {
      if (!s.redirectsToHttps() || hostHeader == null || s.getHost() == null) continue;
      if (!hostOnly(hostHeader).equalsIgnoreCase(hostOnly(s.getHost()))) continue;
      if (s.getBasePath() == null || uri.startsWith(s.getBasePath())) return s;
    }
    return null;
  }

  private static String hostOnly(String h){
    int c = h.indexOf(':');
    return c < 0 ? h : h.substring(0, c);
  }

  /** Same as comparing "host:port" strings case-insensitively (a host may carry its own ":port"), without allocating. */
  static boolean sameHostPort(String inHost, String inPort, String rHost, String rPort) {
    if (inHost == null || rHost == null) return false;
    int ic = inHost.indexOf(':'), rc = rHost.indexOf(':');
    int ihl = ic >= 0 ? ic : inHost.length(), rhl = rc >= 0 ? rc : rHost.length();
    if (ihl != rhl || !inHost.regionMatches(true, 0, rHost, 0, ihl)) return false;
    // compare the ports in place (no substrings): "host:port" or the separate port field
    String ip = ic >= 0 ? inHost : inPort; int ipFrom = ic >= 0 ? ic + 1 : 0;
    String rp = rc >= 0 ? rHost : rPort;   int rpFrom = rc >= 0 ? rc + 1 : 0;
    if (ip == null || rp == null) return ip == rp;
    int ipLen = ip.length() - ipFrom, rpLen = rp.length() - rpFrom;
    return ipLen == rpLen && ip.regionMatches(true, ipFrom, rp, rpFrom, ipLen);
  }

  /** True when some route selects on header or token values, so requests need their key map built. */
  public boolean hasKeyLookupRoutes(){
    for (SourceSystem s : sourceSystsems) {
      Map<String, List<String>> m = s.getKeyLookupMap();
      if (m != null && !m.isEmpty()) return true;
    }
    return false;
  }

  public RouteTarget findTarget(String id){
    SourceSystem ss =sourceSystsems.stream().filter(s->s.getId().equalsIgnoreCase(id)).findFirst().orElse(null) ;
    if(ss!=null){
      TargetSystem ts =  targetSystemMap.get(ss.getTarget());
      return new RouteTarget(ss,ts);
    }
    return null;
  }

  /** Routes listening on this host name and port (any path). Used to choose protocols before a request is read. */
  public List<SourceSystem> routesFor(String host, int port){
    if (host == null) return List.of();
    String p = String.valueOf(port);
    List<SourceSystem> out = new ArrayList<>();
    for (SourceSystem s : sourceSystsems) {
      if (s.getHost() == null) continue;
      String h = s.getHost();
      String sp = s.getPort();
      int colon = h.indexOf(':');
      if (colon > 0) { sp = h.substring(colon + 1); h = h.substring(0, colon); }
      if (h.equalsIgnoreCase(host) && p.equals(sp)) out.add(s);
    }
    return out;
  }

  /** HTTP/2 may be negotiated for this host name on this port: true unless every route for it turned HTTP/2 off. */
  public boolean http2Allowed(String host, int port){
    List<SourceSystem> rs = routesFor(host, port);
    return rs.isEmpty() || rs.stream().anyMatch(SourceSystem::http2Enabled);
  }

  /** HTTP/3 may be used for this host name on this port: true unless every route for it turned HTTP/3 off. */
  public boolean http3Allowed(String host, int port){
    List<SourceSystem> rs = routesFor(host, port);
    return rs.isEmpty() || rs.stream().anyMatch(SourceSystem::http3Enabled);
  }

  public List<SourceSystem> getSourceSystsems(){
    return  sourceSystsems;
  }
  public Map<String, TargetSystem> getTargetSystems(){
    return  targetSystemMap;
  }

  public List<HostGroup> getHostGroups(){
    return  hostGroups;
  }

}
