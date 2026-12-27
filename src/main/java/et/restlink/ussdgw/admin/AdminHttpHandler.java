package et.restlink.ussdgw.admin;

import et.restlink.ussdgw.admin.smpp.SmppAdminBindings;
import et.restlink.ussdgw.admin.smpp.SmppAdminController;
import et.restlink.ussdgw.bootstrap.ClusterBootstrap;
import et.restlink.ussdgw.bridge.AdaptiveTimeout;
import et.restlink.ussdgw.bridge.UssdSagaCoordinator;
import et.restlink.ussdgw.bridge.VirtualSessionBridge;
import et.restlink.ussdgw.bridge.VirtualSessionStore;
import et.restlink.ussdgw.cdr.CdrFileLedger;
import et.restlink.ussdgw.cdr.CdrMenuTape;
import et.restlink.ussdgw.cdr.CdrRecord;
import et.restlink.ussdgw.cdr.CdrService;
import et.restlink.ussdgw.cdr.CdrServiceStatuses;
import et.restlink.ussdgw.cdr.CdrSessionDigest;
import et.restlink.ussdgw.cdr.CdrSessionSpine;
import et.restlink.ussdgw.cdr.CdrStatuses;
import et.restlink.ussdgw.cdr.CdrUssdSnippet;
import et.restlink.ussdgw.config.SmppConfigSupport;
import et.restlink.ussdgw.config.Ss7ConfigSupport;
import et.restlink.ussdgw.config.UssdConfigService;
import et.restlink.ussdgw.ra.smpp.SmppEndpointRegistry;
import et.restlink.ussdgw.service.AsPullClient;
import et.restlink.ussdgw.service.BridgeGateScheduler;
import et.restlink.ussdgw.service.GatedAsNotifyService;
import et.restlink.ussdgw.service.GrpcApplyService;
import et.restlink.ussdgw.service.HttpApplyService;
import et.restlink.ussdgw.service.PendingMap2MapRegistry;
import et.restlink.ussdgw.service.SmppApplyService;
import et.restlink.ussdgw.service.Ss7ApplyService;
import et.restlink.ussdgw.telemetry.AppTelemetry;
import et.restlink.ussdgw.telemetry.Map2MapTelemetry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.microjainslee.admin.RaAdminHttpResponse;
import com.microjainslee.monitor.MonitorHandler;
import com.microjainslee.telemetry.TelemetryPort;
import com.microjainslee.ra.httpserver.admin.HttpServerAdminBindings;
import com.microjainslee.ra.jss7.admin.Ss7AdminBindings;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Admin + Monitor Hub HTTP surface (OTA pattern).
 * Plane GETs {@code /admin/ss7|smpp|http} serve Routing-style form shells (no hub redirect).
 * {@code /admin/ss7/config} aliases the same panel for POST/HTMX. Monitor Hub = metrics only.
 */
@ApplicationScoped
public class AdminHttpHandler {
    private static final Logger LOG = LogManager.getLogger(AdminHttpHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Per-correlation timeline rows in CDR expand (newest-first query, then reversed). */
    private static final int CDR_TIMELINE_LIMIT = 16;

    @Inject UssdConfigService config;
    @Inject LinkStatusService linkStatus;
    @Inject CdrService cdr;
    @Inject CdrFileLedger cdrFileLedger;
    @Inject et.restlink.ussdgw.cdr.clickhouse.CdrClickHouseSink cdrClickHouse;
    @Inject VirtualSessionBridge bridge;
    @Inject VirtualSessionStore store;
    @Inject AdaptiveTimeout adaptive;
    @Inject AdminCatalogHandler catalog;
    @Inject AdminPlaneHandler planes;
    @Inject AdminCampaignHandler campaigns;
    @Inject AdminMyCampaignHandler myCampaigns;
    @Inject AdminAppUserHandler appUsers;
    @Inject AdminSipTrunkHandler sipTrunks;
    @Inject AdminLabMoHandler labMo;
    @Inject HttpApplyService httpApply;
    @Inject GrpcApplyService grpcApply;
    @Inject AdminHttpAsModeHandler httpAsModes;
    @Inject SmppApplyService smppApply;
    @Inject Ss7ApplyService ss7Apply;
    @Inject SmppConfigSupport smppConfig;
    @Inject Ss7ConfigSupport ss7Config;
    @Inject SmppEndpointRegistry smppRegistry;
    @Inject AdminAuthService adminAuth;
    @Inject AdminPageRenderer pages;
    @Inject AdminNavRenderer nav;
    @Inject BridgeGateScheduler bridgeGate;
    @Inject AsPullClient asPull;
    @Inject UssdSagaCoordinator saga;
    @Inject Map2MapTelemetry map2MapTelemetry;
    @Inject PendingMap2MapRegistry pendingMap2Map;
    @Inject GatedAsNotifyService gatedAsNotify;
    @Inject AppTelemetry appTelemetry;
    @Inject et.restlink.ussdgw.bridge.GatedSessionRegistry gatedSessions;
    @Inject et.restlink.ussdgw.profile.UssdUserProfileStore userProfiles;
    @Inject et.restlink.ussdgw.api.classic.ClassicNiHttpPark niHttpPark;
    @Inject ClusterBootstrap clusterBootstrap;

    /**
     * {@code Secure} on the admin session cookie. Defaults to on; the plain-HTTP Digicom lab
     * (nginx :80 → :8088, no TLS) sets {@code ussd.admin.cookie-secure=false}. Field initialisers
     * mirror {@code defaultValue} so non-CDI construction in tests is fail-closed too.
     */
    @ConfigProperty(name = "ussd.admin.cookie-secure", defaultValue = "true")
    boolean cookieSecure = true;

    /** Double-submit CSRF on cookie-authenticated POSTs. Lab escape hatch: set to false. */
    @ConfigProperty(name = "ussd.admin.csrf.enabled", defaultValue = "true")
    boolean csrfEnabled = true;

    private volatile MonitorHandler monitorHub;

    /**
     * Admin HTTP reply. Headers stay a flat {@code Map} to match {@code HttpResponseExCommand},
     * but {@code Set-Cookie} may carry multiple values joined by {@link #SET_COOKIE_SEP} —
     * ra-http-server expands them with {@code addHeader} so login can emit session + CSRF
     * cookies on one 302.
     */
    public record HttpReply(int status, String contentType, byte[] body, Map<String, String> headers) {
        /** Joiner for multiple Set-Cookie values inside the flat header map. */
        public static final String SET_COOKIE_SEP = "\n";

        public static HttpReply html(String html) {
            return new HttpReply(200, "text/html; charset=utf-8",
                    html.getBytes(StandardCharsets.UTF_8), Map.of());
        }
        public static HttpReply json(int status, Object node) {
            try {
                return new HttpReply(status, "application/json",
                        JSON.writeValueAsBytes(node), Map.of());
            } catch (Exception e) {
                return new HttpReply(500, "application/json",
                        "{\"error\":\"serialize\"}".getBytes(StandardCharsets.UTF_8), Map.of());
            }
        }
        public static HttpReply text(int status, String body) {
            return new HttpReply(status, "text/plain; charset=utf-8",
                    body.getBytes(StandardCharsets.UTF_8), Map.of());
        }
        public static HttpReply bytes(String contentType, byte[] body) {
            return new HttpReply(200, contentType, body == null ? new byte[0] : body, Map.of());
        }
        public static HttpReply notFound() {
            return text(404, "not found");
        }
        public static HttpReply redirect(String location) {
            return new HttpReply(302, "text/plain; charset=utf-8",
                    ("Redirect: " + location).getBytes(StandardCharsets.UTF_8),
                    Map.of("Location", location));
        }
        public HttpReply withHeader(String name, String value) {
            Map<String, String> h = new LinkedHashMap<>(
                    headers == null ? Map.of() : headers);
            h.put(name, value);
            return new HttpReply(status, contentType, body, Map.copyOf(h));
        }

        /** Append a Set-Cookie without clobbering ones already on this reply. */
        public HttpReply addSetCookie(String cookie) {
            if (cookie == null || cookie.isBlank()) {
                return this;
            }
            Map<String, String> h = new LinkedHashMap<>(
                    headers == null ? Map.of() : headers);
            String existing = null;
            String existingKey = null;
            for (Map.Entry<String, String> e : h.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase("Set-Cookie")) {
                    existing = e.getValue();
                    existingKey = e.getKey();
                    break;
                }
            }
            if (existingKey != null) {
                h.remove(existingKey);
            }
            if (existing == null || existing.isBlank()) {
                h.put("Set-Cookie", cookie);
            } else {
                h.put("Set-Cookie", existing + SET_COOKIE_SEP + cookie);
            }
            return new HttpReply(status, contentType, body, Map.copyOf(h));
        }
    }

    /**
     * Bind SMPP + SS7 Monitor Hub hooks (call once after Apply services are ready).
     */
    public void wireRaAdminHub() {
        SmppAdminBindings.bindRegistry(smppRegistry);
        SmppAdminBindings.bindHooks(
                smppApply::apply,
                smppApply::start,
                smppApply::stop,
                smppConfig::validateHookJson,
                smppConfig::activeJsonOrLab,
                smppConfig::saveHookJson);
        Ss7AdminBindings.bindHooks(
                ss7Apply::apply,
                ss7Apply::start,
                ss7Apply::stop,
                ss7Config::validateHookJson,
                ss7Config::activeJsonOrProps,
                json -> {
                    String r = ss7Config.saveHookJson(json);
                    if (r != null && r.startsWith("{\"ok\":true")) {
                        Ss7AdminBindings.setLastConfigJson(json);
                    }
                    return r;
                });
        HttpServerAdminBindings.bindAppPanels(httpAsModes::hubGet, httpAsModes::hubPost);
        TelemetryPort tp = appTelemetry != null ? appTelemetry.port() : null;
        this.monitorHub = new MonitorHandler(tp);
        LOG.info("[admin] RA admin hub wired (jainslee-monitor + telemetry={} + smpp/ss7/http panels)",
                tp != null ? "on" : "off");
    }

    public void clearRaAdminHub() {
        SmppAdminBindings.clear();
        Ss7AdminBindings.clearHooks();
        HttpServerAdminBindings.clearAppPanels();
        monitorHub = null;
    }

    private MonitorHandler monitor() {
        MonitorHandler h = monitorHub;
        if (h == null) {
            synchronized (this) {
                h = monitorHub;
                if (h == null) {
                    TelemetryPort tp = appTelemetry != null ? appTelemetry.port() : null;
                    h = new MonitorHandler(tp);
                    monitorHub = h;
                }
            }
        }
        return h;
    }

    public boolean authorized(Map<String, String> headers, Map<String, String> query) {
        return adminAuth.authenticate(headers, query).isPresent();
    }

    public Optional<HttpReply> tryHandle(String method, String path,
                                         Map<String, String> headers,
                                         Map<String, String> query,
                                         String body) {
        if (path == null) return Optional.empty();
        String p = path.startsWith("/") ? path : "/" + path;
        if (p.equals("/health") || p.equals("/healthz")) {
            return Optional.of(HttpReply.json(200, Map.of(
                    "status", "UP",
                    "ss7.live", linkStatus.isM3uaRouteReady())));
        }

        Optional<AdminAuthService.Principal> principal = adminAuth.authenticate(headers, query);

        if (isMonitorHubPath(p)) {
            if (!isPublicMonitorStatic(method, p) && principal.isEmpty()) {
                return Optional.of(HttpReply.text(401, "unauthorized"));
            }
            AdminRequestContext.set(principal.orElse(null));
            try {
                Optional<RaAdminHttpResponse> hit = monitor().handle(method, p, query, body);
                return hit.map(AdminHttpHandler::toHttpReply);
            } finally {
                AdminRequestContext.clear();
            }
        }

        if (!(p.startsWith("/admin") || p.equals("/"))) {
            return Optional.empty();
        }

        boolean sessionOk = hasBrowserSession(principal);

        // Root → login first (OTA lab UX for Digicom); session holders go to dashboard
        if (p.equals("/")) {
            return Optional.of(HttpReply.redirect(sessionOk ? "/admin" : "/admin/login"));
        }
        if (p.startsWith("/admin/static/")) {
            try {
                return Optional.of(pages.staticResource(p.substring("/admin/static/".length())));
            } catch (Exception e) {
                return Optional.of(HttpReply.notFound());
            }
        }
        if (p.equals("/admin/login")) {
            if (sessionOk && !"POST".equalsIgnoreCase(method)) {
                return Optional.of(HttpReply.redirect("/admin"));
            }
            if ("POST".equalsIgnoreCase(method)) {
                return Optional.of(handleLoginPost(body));
            }
            try {
                return Optional.of(pages.pageWith("login.html",
                        nav.adminPageVars(false, Map.of("{{ERROR}}", ""))));
            } catch (Exception e) {
                return Optional.of(HttpReply.html("<form method=post action=/admin/login>"
                        + "user<input name=username> pass<input name=password type=password>"
                        + "<button>Login</button></form>"));
            }
        }
        if (p.equals("/admin/logout")) {
            return Optional.of(HttpReply.redirect("/admin/login")
                    .addSetCookie(SignedSessionCookie.clearCookieHeader(cookieSecure))
                    .addSetCookie(SignedSessionCookie.clearCsrfCookieHeader(cookieSecure)));
        }

        // Browser HTML shells require a form-login session cookie (API key alone is not enough).
        // API key / Basic still authorize HTMX fragments + JSON for automation.
        if (wantsShellPage(method, headers, p)) {
            if (!sessionOk) {
                return Optional.of(HttpReply.redirect("/admin/login"));
            }
            AdminAuthService.Principal shellWho = principal.orElse(null);
            if (isIdentityAdminPath(p) && !isAdminRole(shellWho)) {
                return Optional.of(identityForbidden(shellWho));
            }
            Optional<HttpReply> shell = serveShellPage(p, shellWho, query)
                    .map(r -> withCsrfCookie(r, headers));
            if (shell.isPresent()) return shell;
        }

        if (principal.isEmpty() && !isPublicAsset(p)) {
            return Optional.of(HttpReply.text(401, "unauthorized"));
        }

        AdminAuthService.Principal who = principal.orElse(null);

        // User / tenant management creates and re-roles principals — ADMIN only. OPS is scoped
        // with ADMIN for the SS7 stack editor, not for identity CRUD.
        if (isIdentityAdminPath(p) && !isAdminRole(who)) {
            return Optional.of(identityForbidden(who));
        }

        if ("POST".equalsIgnoreCase(method)) {
            Optional<HttpReply> csrf = csrfFailure(method, headers, who);
            if (csrf.isPresent()) return csrf;
            Optional<HttpReply> post = handlePost(p, body, who);
            if (post.isPresent()) return post;
        }

        String tab = query == null ? null : query.get("tab");
        return switch (p) {
            case "/admin/status" -> Optional.of(statusHtml());
            case "/admin/status.json" -> Optional.of(statusJson());
            case "/admin/cdr", "/admin/cdr/partial" -> Optional.of(cdrRowsReply(query, who));
            case "/admin/bridge" -> Optional.of(planes.bridgeGet());
            case "/admin/ss7", "/admin/ss7/config" -> Optional.of(planes.ss7Get(who));
            case "/admin/ss7/status" -> Optional.of(planes.ss7StatusGet());
            case "/admin/hlr", "/admin/hlr/config" -> Optional.of(planes.hlrGet(who));
            case "/admin/smpp", "/admin/smpp/config" -> Optional.of(planes.smppGet());
            case "/admin/smpp/status" -> Optional.of(planes.smppStatusGet());
            case "/admin/http", "/admin/http/config" -> Optional.of(planes.httpGet());
            case "/admin/http/sync" -> Optional.of(httpAsModes.get("sync", who));
            case "/admin/http/async" -> Optional.of(httpAsModes.get("async", who));
            case "/admin/http/callback" -> Optional.of(httpAsModes.get("callback", who));
            case "/admin/grpc" -> Optional.of(planes.grpcGet());
            case "/admin/sip/trunks" -> {
                if (who != null && who.isTenantScoped()) {
                    yield Optional.of(HttpReply.text(403, "forbidden for TENANT role"));
                }
                yield Optional.of(sipTrunks.get());
            }
            case "/admin/routing", "/admin/rules", "/admin/routing/partial" ->
                    Optional.of(catalog.routingGet(who));
            case "/admin/tenants", "/admin/tenants/partial" -> Optional.of(catalog.tenantsGet(who));
            case "/admin/users", "/admin/users/partial" -> Optional.of(catalog.usersGet(who));
            case "/admin/app-users", "/admin/app-users/partial" -> Optional.of(appUsers.get(who));
            case "/admin/campaigns" -> Optional.of(campaigns.get(who));
            case "/admin/my-campaigns" -> Optional.of(myCampaigns.get(who));
            case "/admin/monitor-feed" -> Optional.of(HttpReply.json(200, monitorFeedMap()));
            case "/admin/lab/mo", "/admin/lab-mo" -> Optional.of(labMo.get(who));
            case "/admin", "/admin/" -> Optional.of(statusHtml());
            case "/admin/hub", "/admin/links", "/admin/links/ss7", "/admin/links/smpp",
                 "/admin/links/http", "/telemetry/partial" -> Optional.of(
                    HttpReply.html(linkStatus.htmlPartial(resolveLinkTab(p, tab))));
            case "/admin/links/smpp.html" -> Optional.of(HttpReply.html(
                    new SmppAdminController().statusHtml(null).bodyAsString()));
            default -> {
                if (p.startsWith("/admin/")) {
                    String name = p.substring(p.lastIndexOf('/') + 1);
                    yield Optional.of(serveFile(name));
                }
                yield Optional.empty();
            }
        };
    }

    private HttpReply handleLoginPost(String body) {
        Map<String, String> form = parseForm(body);
        Optional<String> token = adminAuth.login(form.get("username"), form.get("password"));
        if (token.isEmpty()) {
            try {
                return pages.pageWith("login.html", nav.adminPageVars(false,
                        Map.of("{{ERROR}}", "Invalid username or password")));
            } catch (Exception e) {
                return HttpReply.text(401, "invalid credentials");
            }
        }
        // Session + CSRF on the same 302. Multiple Set-Cookie values are newline-joined in the
        // flat Map and expanded by ra-http-server (addHeader). See HttpReply.addSetCookie.
        String csrf = SignedSessionCookie.csrfToken(adminAuth.sessionHmacSecret(), token.get());
        return HttpReply.redirect("/admin")
                .addSetCookie(SignedSessionCookie.setCookieHeader(token.get(), cookieSecure))
                .addSetCookie(SignedSessionCookie.setCsrfCookieHeader(csrf, cookieSecure));
    }

    /** Refresh the JS-readable CSRF companion on every shell page load (HTMX SPA stays current). */
    private HttpReply withCsrfCookie(HttpReply reply, Map<String, String> headers) {
        if (!csrfEnabled) return reply;
        Optional<String> session =
                SignedSessionCookie.extractFromCookieHeader(headerValue(headers, "Cookie"));
        if (session.isEmpty()) return reply;
        String csrf = SignedSessionCookie.csrfToken(adminAuth.sessionHmacSecret(), session.get());
        if (csrf.isEmpty()) return reply;
        return reply.addSetCookie(SignedSessionCookie.setCsrfCookieHeader(csrf, cookieSecure));
    }

    /**
     * Double-submit CSRF check. Only cookie-authenticated mutations need it: an API-key or Basic
     * caller supplies its own credential per request, so it cannot be ridden by a foreign origin.
     */
    private Optional<HttpReply> csrfFailure(String method, Map<String, String> headers,
                                            AdminAuthService.Principal who) {
        if (!csrfEnabled || !"POST".equalsIgnoreCase(method)) return Optional.empty();
        if (who == null || !who.fromSession()) return Optional.empty();
        Optional<String> session =
                SignedSessionCookie.extractFromCookieHeader(headerValue(headers, "Cookie"));
        if (session.isEmpty()) return Optional.empty();
        String presented = headerValue(headers, SignedSessionCookie.CSRF_HEADER);
        if (SignedSessionCookie.csrfMatches(adminAuth.sessionHmacSecret(), session.get(),
                presented)) {
            return Optional.empty();
        }
        LOG.warn("[admin] CSRF token missing/invalid on session POST by username={}",
                who.username());
        return Optional.of(HttpReply.text(403,
                "CSRF token missing or invalid — reload /admin/login "
                        + "(lab escape hatch: ussd.admin.csrf.enabled=false)"));
    }

    private static String headerValue(Map<String, String> headers, String name) {
        if (headers == null || name == null) return null;
        String v = headers.get(name);
        if (v != null) return v;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue();
        }
        return null;
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> m = new LinkedHashMap<>();
        if (body == null || body.isBlank()) return m;
        for (String part : body.split("&")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String k = urlDecode(part.substring(0, eq));
            String v = urlDecode(part.substring(eq + 1));
            m.put(k, v);
        }
        return m;
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            return s;
        }
    }

    /**
     * Browser navigation to a shell route (no HX-Request) → disk template.
     * HTMX fragment loads keep returning Java panel HTML.
     */
    static boolean wantsShellPage(String method, Map<String, String> headers, String path) {
        if (method == null || !"GET".equalsIgnoreCase(method)) return false;
        if (headers != null) {
            String hx = headers.get("HX-Request");
            if (hx == null) {
                for (var e : headers.entrySet()) {
                    if (e.getKey() != null && e.getKey().equalsIgnoreCase("HX-Request")) {
                        hx = e.getValue();
                        break;
                    }
                }
            }
            if ("true".equalsIgnoreCase(hx)) return false;
        }
        return shellTemplateName(path) != null;
    }

    private Optional<HttpReply> serveShellPage(String path, AdminAuthService.Principal who,
                                               Map<String, String> query) {
        String name = shellTemplateName(path);
        if (name == null || pages == null || nav == null) return Optional.empty();
        boolean loggedIn = who != null && who.fromSession();
        try {
            Map<String, String> extra = shellExtraVars(name, who, query);
            return Optional.of(pages.pageWith(name, nav.adminPageVars(who, loggedIn, extra)));
        } catch (Exception e) {
            LOG.warn("[admin] shell page {}: {}", name, e.toString());
            return Optional.empty();
        }
    }

    private Map<String, String> shellExtraVars(String name, AdminAuthService.Principal who,
                                               Map<String, String> query) {
        return switch (name) {
            case "cdr.html" -> cdrPageVars(query, who);
            case "routing.html" -> catalog.routingPageVars(who, query);
            case "tenants.html" -> catalog.tenantsPageVars();
            case "users.html" -> catalog.usersPageVars();
            case "bridge.html" -> planes.bridgePageVars();
            case "ss7.html" -> planes.ss7PageVars(who);
            case "smpp.html" -> planes.smppPageVars();
            case "http.html" -> planes.httpPageVars();
            case "grpc.html" -> planes.grpcPageVars();
            case "diameter.html" -> planes.diameterPageVars();
            case "sip.html" -> {
                Map<String, String> m = new LinkedHashMap<>(planes.sipPageVars());
                m.putAll(sipTrunks.pageVars());
                yield m;
            }
            case "hlr.html" -> planes.hlrPageVars(who);
            case "campaigns.html" -> campaigns.pageVars(who);
            case "my-campaigns.html" -> myCampaigns.pageVars(who);
            case "app-users.html" -> appUsers.pageVars(who);
            case "lab-mo.html" -> labMo.pageVars(who);
            case "index.html" -> monitorStripVars();
            default -> Map.of();
        };
    }

    private Map<String, String> monitorStripVars() {
        Map<String, Object> feed = monitorFeedMap();
        StringBuilder strip = new StringBuilder();
        strip.append("<section class=\"mb-8 rounded-lg border border-ink-line bg-ink-panel/80 p-4\">");
        strip.append("<p class=\"text-xs uppercase tracking-[0.25em] text-signal\">Monitor strip</p>");
        strip.append("<div class=\"mt-3 grid gap-3 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-6 font-mono text-xs\">");
        strip.append(monitorCell("ss7.live", feed.get("ss7.live")));
        strip.append(monitorCell("smpp.live", feed.get("smpp.live")));
        strip.append(monitorCell("http.niPushUrl", feed.get("http.niPushUrl")));
        strip.append(monitorCell("grpc.pushEndpoint", feed.get("grpc.pushEndpoint")));
        strip.append(monitorCell("map2map.armed", feed.get("map2map.armed")));
        strip.append(monitorCell("map2map.pending", feed.get("map2map.pending")));
        strip.append(monitorCell("scheduler.gateTicks", feed.get("scheduler.gateTicks")));
        strip.append(monitorCell("map2map.gatedDuringHop", feed.get("map2map.gatedDuringHop")));
        strip.append("</div>");
        strip.append("<p class=\"mt-3 text-sm text-ink-mute\">Truth from LinkStatusService · ")
                .append("<a class=\"text-signal hover:underline\" href=\"/admin/monitor-feed\">JSON feed</a> · ")
                .append("<a class=\"text-signal hover:underline\" href=\"/admin/status.json\">status.json</a> · ")
                .append("<a class=\"text-signal hover:underline\" href=\"/telemetry/?tab=ss7\">Monitor Hub</a></p>");
        strip.append("</section>");
        return Map.of("{{MONITOR_STRIP}}", strip.toString());
    }

    private static String monitorCell(String k, Object v) {
        return "<div class=\"rounded-md border border-ink-line bg-ink-panel/60 p-3\">"
                + "<div class=\"text-ink-mute\">" + esc(k) + "</div>"
                + "<div class=\"mt-1 break-all text-slate-100\">" + esc(String.valueOf(v)) + "</div></div>";
    }

    Map<String, Object> monitorFeedMap() {
        Map<String, Object> m = new LinkedHashMap<>(linkStatus.snapshot());
        String ni = config.httpNiPath();
        m.put("http.niPushUrl", PublicPushUrls.publicNiPushUrl(
                config.publicBaseUrl(), httpApply.listenHost(), httpApply.listenPort(), ni));
        m.put("grpc.pushEndpoint", PublicPushUrls.publicGrpcPushEndpoint(
                config.publicBaseUrl(), grpcApply.listenPort()));
        m.put("links.ss7", "/admin/ss7");
        m.put("links.http", "/admin/http");
        m.put("links.grpc", "/admin/grpc");
        if (bridgeGate != null) {
            m.put("scheduler.gateTicks", bridgeGate.gateTicks());
            m.put("scheduler.map2mapExpired", bridgeGate.map2mapExpired());
            m.put("scheduler.sriExpired", bridgeGate.sriExpired());
        }
        if (map2MapTelemetry != null) {
            int pending = pendingMap2Map != null ? pendingMap2Map.size() : 0;
            m.putAll(map2MapTelemetry.snapshot(pending));
        }
        if (gatedAsNotify != null) {
            m.put("gated.asPushed", gatedAsNotify.pushed());
            m.put("gated.asSkipped", gatedAsNotify.skipped());
        }
        if (gatedSessions != null) {
            try {
                m.put("bridge.gated.size", gatedSessions.size());
                m.put("bridge.gated.max", gatedSessions.maxEntries());
                m.put("bridge.gated.evicted", gatedSessions.evictedCount());
            } catch (RuntimeException ignored) {
                // best-effort telemetry
            }
        }
        if (userProfiles != null) {
            try {
                m.put("ussdUser.size", userProfiles.size());
                m.put("ussdUser.max", userProfiles.maxProfiles());
                m.put("ussdUser.ttlMs", userProfiles.profileTtlMs());
                m.put("ussdUser.lastSweepRemoved", userProfiles.lastSweepRemoved());
            } catch (RuntimeException ignored) {
                // best-effort telemetry
            }
        }
        if (niHttpPark != null) {
            try {
                m.put("ni.park.size", niHttpPark.size());
            } catch (RuntimeException ignored) {
                // best-effort telemetry
            }
        }
        return m;
    }

    static String shellTemplateName(String path) {
        if (path == null) return null;
        return switch (path) {
            case "/admin", "/admin/" -> "index.html";
            case "/admin/routing", "/admin/rules" -> "routing.html";
            case "/admin/bridge" -> "bridge.html";
            case "/admin/campaigns" -> "campaigns.html";
            case "/admin/my-campaigns" -> "my-campaigns.html";
            case "/admin/app-users" -> "app-users.html";
            case "/admin/cdr" -> "cdr.html";
            case "/admin/tenants" -> "tenants.html";
            case "/admin/users" -> "users.html";
            case "/admin/lab/mo", "/admin/lab-mo" -> "lab-mo.html";
            case "/admin/http/sync" -> "http-sync.html";
            case "/admin/http/async" -> "http-async.html";
            case "/admin/http/callback" -> "http-callback.html";
            case "/admin/grpc" -> "grpc.html";
            case "/admin/diameter", "/admin/diameter/config" -> "diameter.html";
            case "/admin/sip", "/admin/sip/config" -> "sip.html";
            case "/admin/hlr", "/admin/hlr/config" -> "hlr.html";
            case "/admin/ss7", "/admin/ss7/config" -> "ss7.html";
            case "/admin/smpp", "/admin/smpp/config" -> "smpp.html";
            case "/admin/http", "/admin/http/config" -> "http.html";
            default -> null;
        };
    }

    private static String resolveLinkTab(String path, String tab) {
        if (tab != null && !tab.isBlank()) return tab;
        if (path.endsWith("/ss7")) return "ss7";
        if (path.endsWith("/smpp") || path.endsWith("/smpp.html")) return "smpp";
        if (path.endsWith("/http")) return "http";
        if (path.endsWith("/grpc")) return "grpc";
        if (path.endsWith("/diameter")) return "diameter";
        if (path.endsWith("/sip")) return "sip";
        return "all";
    }

    static boolean isMonitorHubPath(String path) {
        return path.equals("/telemetry") || path.startsWith("/telemetry/")
                || path.equals("/api/admin/dashboards")
                || path.startsWith("/admin/ra/")
                || path.startsWith("/api/ra/")
                || path.startsWith("/api/telemetry/")
                || path.equals("/api/autonomous/health")
                || path.startsWith("/api/ai");
    }

    /** Inert Monitor Hub assets only — never anything that renders live plane state. */
    private static final java.util.Set<String> PUBLIC_STATIC_EXTENSIONS = java.util.Set.of(
            ".js", ".css", ".svg", ".png", ".ico", ".map", ".woff", ".woff2");

    /**
     * Anonymous GET allowlist for the Monitor Hub. Restricted to static assets by extension:
     * {@code partial/} fragments render live plane state and metrics, so they need a principal
     * like every other data surface. The hub shell itself is served to authenticated users.
     */
    static boolean isPublicMonitorStatic(String method, String path) {
        if (method == null || (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method))) {
            return false;
        }
        if (path.startsWith("/telemetry/") || path.startsWith("/admin/ra/")) {
            return hasPublicStaticExtension(path);
        }
        return false;
    }

    private static boolean hasPublicStaticExtension(String path) {
        int slash = path.lastIndexOf('/');
        String file = (slash < 0 ? path : path.substring(slash + 1)).toLowerCase();
        int dot = file.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        return PUBLIC_STATIC_EXTENSIONS.contains(file.substring(dot));
    }

    private static HttpReply toHttpReply(RaAdminHttpResponse r) {
        String ct = r.contentType();
        Map<String, String> headers = r.headers() == null ? Map.of() : r.headers();
        if (ct != null && (ct.startsWith("image/") || ct.equals("application/octet-stream"))) {
            return new HttpReply(r.status(), ct, r.body(), headers);
        }
        return new HttpReply(r.status(), ct,
                r.bodyAsString().getBytes(StandardCharsets.UTF_8), headers);
    }

    private Optional<HttpReply> handlePost(String p, String body, AdminAuthService.Principal who) {
        try {
            if (who != null && who.isTenantScoped()) {
                // TENANT: routing, my-campaigns, app-users (own tenant); no plane/admin campaigns
                return switch (p) {
                    case "/admin/routing", "/admin/rules" -> Optional.of(catalog.routingPost(body, who));
                    case "/admin/my-campaigns" -> Optional.of(myCampaigns.post(body, who));
                    case "/admin/app-users" -> Optional.of(appUsers.post(body, who));
                    case "/admin/lab/mo" -> Optional.of(labMo.post(body, who));
                    case "/admin/http/sync" -> Optional.of(httpAsModes.post("sync", body, who));
                    case "/admin/http/async" -> Optional.of(httpAsModes.post("async", body, who));
                    case "/admin/http/callback" -> Optional.of(httpAsModes.post("callback", body, who));
                    case "/admin/campaigns", "/admin/tenants", "/admin/users",
                         "/admin/ss7", "/admin/ss7/config", "/admin/ss7/apply", "/admin/ss7/start", "/admin/ss7/stop",
                         "/admin/hlr", "/admin/hlr/config", "/admin/hlr/apply",
                         "/admin/smpp", "/admin/smpp/config", "/admin/smpp/apply", "/admin/smpp/start", "/admin/smpp/stop",
                         "/admin/http", "/admin/http/config", "/admin/http/apply", "/admin/http/start", "/admin/http/stop",
                         "/admin/grpc", "/admin/grpc/apply", "/admin/grpc/start", "/admin/grpc/stop",
                         "/admin/diameter", "/admin/diameter/config", "/admin/diameter/apply",
                         "/admin/diameter/start", "/admin/diameter/stop",
                         "/admin/sip", "/admin/sip/config", "/admin/sip/apply",
                         "/admin/sip/start", "/admin/sip/stop", "/admin/sip/trunks",
                         "/admin/bridge" ->
                            Optional.of(HttpReply.text(403, "forbidden for TENANT role"));
                    default -> Optional.empty();
                };
            }
            return switch (p) {
                case "/admin/ss7", "/admin/ss7/config",
                     "/admin/ss7/apply", "/admin/ss7/start", "/admin/ss7/stop" ->
                        Optional.of(delegatePlanePost("ss7", p, body, who));
                case "/admin/hlr", "/admin/hlr/config", "/admin/hlr/apply" ->
                        Optional.of(delegatePlanePost("hlr", p, body, who));
                case "/admin/smpp", "/admin/smpp/config",
                     "/admin/smpp/apply", "/admin/smpp/start", "/admin/smpp/stop" ->
                        Optional.of(delegatePlanePost("smpp", p, body, who));
                case "/admin/http", "/admin/http/config",
                     "/admin/http/apply", "/admin/http/start", "/admin/http/stop" ->
                        Optional.of(delegatePlanePost("http", p, body, who));
                case "/admin/grpc", "/admin/grpc/apply", "/admin/grpc/start", "/admin/grpc/stop" ->
                        Optional.of(delegatePlanePost("grpc", p, body, who));
                case "/admin/diameter", "/admin/diameter/config",
                     "/admin/diameter/apply", "/admin/diameter/start", "/admin/diameter/stop" ->
                        Optional.of(delegatePlanePost("diameter", p, body, who));
                case "/admin/sip", "/admin/sip/config",
                     "/admin/sip/apply", "/admin/sip/start", "/admin/sip/stop" ->
                        Optional.of(delegatePlanePost("sip", p, body, who));
                case "/admin/sip/trunks" -> Optional.of(sipTrunks.post(body));
                case "/admin/bridge" -> Optional.of(planes.bridgePost(body));
                case "/admin/routing", "/admin/rules" -> Optional.of(catalog.routingPost(body, who));
                case "/admin/tenants" -> Optional.of(catalog.tenantsPost(body, who));
                case "/admin/users" -> Optional.of(catalog.usersPost(body, who));
                case "/admin/app-users" -> Optional.of(appUsers.post(body, who));
                case "/admin/campaigns" -> Optional.of(campaigns.post(body, who));
                case "/admin/my-campaigns" -> Optional.of(myCampaigns.post(body, who));
                case "/admin/lab/mo" -> Optional.of(labMo.post(body, who));
                case "/admin/http/sync" -> Optional.of(httpAsModes.post("sync", body, who));
                case "/admin/http/async" -> Optional.of(httpAsModes.post("async", body, who));
                case "/admin/http/callback" -> Optional.of(httpAsModes.post("callback", body, who));
                default -> Optional.empty();
            };
        } catch (RuntimeException ex) {
            return Optional.of(HttpReply.html("<pre>" + esc("error: " + ex.getMessage()) + "</pre>"));
        }
    }

    private HttpReply delegatePlanePost(String plane, String path, String body,
                                        AdminAuthService.Principal who) {
        String action = null;
        if (path.endsWith("/apply")) action = "apply";
        else if (path.endsWith("/start")) action = "start";
        else if (path.endsWith("/stop")) action = "stop";
        String effective = body == null ? "" : body;
        if (action != null) {
            effective = (effective.isBlank() ? "" : effective + "&") + "action=" + action;
        }
        return switch (plane) {
            case "smpp" -> planes.smppPost(effective);
            case "http" -> planes.httpPost(effective);
            case "grpc" -> planes.grpcPost(effective);
            case "diameter" -> planes.diameterPost(effective);
            case "sip" -> planes.sipPost(effective);
            case "hlr" -> planes.hlrPost(effective, who);
            default -> planes.ss7Post(effective, who);
        };
    }

    private boolean isPublicAsset(String p) {
        return p.endsWith(".css") || p.endsWith(".js") || p.endsWith(".svg");
    }

    /** Admin surfaces that mint or re-role principals. */
    static boolean isIdentityAdminPath(String p) {
        return "/admin/users".equals(p) || "/admin/users/partial".equals(p)
                || "/admin/tenants".equals(p) || "/admin/tenants/partial".equals(p);
    }

    /** Null principal = internal/automation call path (admin key already resolved to ADMIN). */
    static boolean isAdminRole(AdminAuthService.Principal who) {
        return who == null || "ADMIN".equals(who.role());
    }

    private static HttpReply identityForbidden(AdminAuthService.Principal who) {
        String role = who == null ? "anonymous" : String.valueOf(who.role());
        return HttpReply.text(403,
                "forbidden — /admin/users and /admin/tenants require role ADMIN (have " + role + ")");
    }

    private static boolean hasBrowserSession(Optional<AdminAuthService.Principal> principal) {
        return principal.isPresent() && principal.get().fromSession();
    }

    private HttpReply statusHtml() {
        Map<String, Object> m = new LinkedHashMap<>(linkStatus.snapshot());
        long sessions = store.size();
        long bridgeCount = bridge.bridgeCount();
        long bridgeRecover = bridge.recoverCount();
        long bridgeZombie = bridge.zombieDrop();
        long gateExpired = bridgeGate != null ? bridgeGate.gateExpired() : 0L;
        long reclaim = bridgeGate != null ? bridgeGate.reclaimCount() : 0L;
        long asRejects = asPull != null ? asPull.openRejects() : 0L;
        long niFail = saga != null ? saga.niFailCount() : 0L;
        long pullFail = saga != null ? saga.pullFailCount() : 0L;
        Map<Integer, Double> ewmaSnap = adaptive.snapshot();
        String ewmaDisplay = AdaptiveTimeout.formatSnapshotForDisplay(ewmaSnap);

        StringBuilder cards = new StringBuilder();
        cards.append(metricCard("Sessions", String.valueOf(sessions), "active virtual sessions"));
        cards.append(metricCard("Bridge", String.valueOf(bridgeCount),
                "recover " + bridgeRecover + " · zombie " + bridgeZombie
                        + (config.bridgeEnabled() ? " · on" : " · off")));
        cards.append(metricCard("Gate", String.valueOf(gateExpired),
                "expired · ticks " + (bridgeGate != null ? bridgeGate.gateTicks() : 0L)
                        + " · reclaim " + reclaim + " · ceiling "
                        + config.asyncGateTimeoutMs() + "ms"));
        cards.append(metricCard("AS / Saga", String.valueOf(asRejects),
                "circuit rejects · NI fail " + niFail + " · pull fail " + pullFail));
        cards.append(metricCard("Adaptive", ewmaDisplay,
                "EWMA · floor " + AdaptiveTimeout.FLOOR_MS + "ms · dialog "
                        + config.dialogTimeoutMs() + "ms"));
        long m2mArmed = map2MapTelemetry != null ? map2MapTelemetry.armedCount() : 0L;
        long m2mPending = pendingMap2Map != null ? pendingMap2Map.size() : 0;
        long m2mGated = map2MapTelemetry != null ? map2MapTelemetry.gatedDuringHopCount() : 0L;
        long m2mAfterBridge = map2MapTelemetry != null
                ? map2MapTelemetry.timeoutAfterBridgeCount() : 0L;
        cards.append(metricCard("MAP2MAP", String.valueOf(m2mArmed),
                "armed · pending " + m2mPending
                        + " · gated-hop " + m2mGated
                        + " · TTL-after-bridge " + m2mAfterBridge
                        + " · hops " + (map2MapTelemetry != null
                        ? map2MapTelemetry.hopStartedCount() : 0L)));
        cards.append(metricCard("Cluster",
                clusterBootstrap != null && clusterBootstrap.clusterActive() ? "ACTIVE" : "OFF",
                clusterBootstrap == null ? "n/a"
                        : "mode " + clusterBootstrap.clusterMode()
                                + " · node " + clusterBootstrap.nodeId()
                                + (clusterBootstrap.blocker() != null
                                ? " · blocker " + shortBlocker(clusterBootstrap.blocker()) : "")));

        StringBuilder sb = new StringBuilder();
        sb.append("<div class=\"status\">");
        sb.append("<div class=\"grid gap-3 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-6\">")
                .append(cards).append("</div>");
        sb.append("<div class=\"table-wrap mt-8\">");
        sb.append("<p class=\"text-xs uppercase tracking-[0.25em] text-signal\">Planes</p>");
        sb.append("<div class=\"ops-section-indent mt-3 link-status\">");
        sb.append(linkStatus.htmlPartial("all"));
        sb.append("</div></div>");
        sb.append("<p class=\"mt-4 text-sm text-ink-mute\">");
        sb.append("Config <a class=\"text-signal hover:underline\" href=\"/admin/ss7\">SS7</a>");
        sb.append(" · <a class=\"text-signal hover:underline\" href=\"/admin/hlr\">HLR</a>");
        sb.append(" · <a class=\"text-signal hover:underline\" href=\"/admin/smpp\">SMPP</a>");
        sb.append(" · <a class=\"text-signal hover:underline\" href=\"/admin/http\">HTTP</a>");
        sb.append(" · <a class=\"text-signal hover:underline\" href=\"/admin/grpc\">gRPC</a>");
        sb.append(" · <a class=\"text-signal hover:underline\" href=\"/admin/diameter\">Diameter</a>");
        sb.append(" · <a class=\"text-signal hover:underline\" href=\"/admin/sip\">SIP</a>");
        sb.append(" · <a class=\"text-signal hover:underline\" href=\"/admin/lab-mo\">Lab MO</a>");
        sb.append(" · <a class=\"text-signal hover:underline\" href=\"/admin/bridge\">Bridge</a>");
        sb.append(" · Hub <a class=\"text-signal hover:underline\" href=\"/telemetry/?tab=ss7\">SS7</a>");
        sb.append(" · <a class=\"text-signal hover:underline\" href=\"/telemetry/?tab=smpp\">SMPP</a>");
        sb.append(" · <a class=\"text-signal hover:underline\" href=\"/admin/cdr\">CDR</a>");
        sb.append(" · JSON <code class=\"font-mono text-slate-300\">/admin/status.json</code>");
        sb.append("</p>");
        sb.append("<details class=\"mt-4 rounded-md border border-ink-line bg-ink-panel/60 p-3\">");
        sb.append("<summary class=\"cursor-pointer text-xs uppercase tracking-[0.18em] text-ink-mute\">Link truth dump</summary>");
        sb.append("<pre class=\"mt-2 max-h-40 overflow-auto font-mono text-xs text-ink-mute\">");
        for (String k : new String[]{
                "ss7.live", "ss7.detail", "smpp.detail", "http.detail", "grpc.detail",
                "diameter.live", "diameter.detail", "sip.live", "sip.detail",
                "cluster.enabled", "cluster.active", "cluster.mode",
                "ss7.overloadControl", "ss7.refusedDialogs",
                "sessions", "bridge.count", "bridge.enabled", "scheduler.gateTicks",
                "bridge.gated.size", "bridge.gated.evicted", "ussdUser.size",
                "adaptive.ewma", "map2map.armed", "map2map.pending", "map2map.gatedDuringHop",
                "map2map.timeoutAfterBridge", "scheduler.map2mapExpired"}) {
            Object v = "sessions".equals(k) ? sessions
                    : "bridge.count".equals(k) ? bridgeCount
                    : "bridge.enabled".equals(k) ? config.bridgeEnabled()
                    : "cluster.enabled".equals(k) ? (clusterBootstrap != null && clusterBootstrap.clusterEnabled())
                    : "cluster.active".equals(k) ? (clusterBootstrap != null && clusterBootstrap.clusterActive())
                    : "cluster.mode".equals(k) ? (clusterBootstrap != null ? clusterBootstrap.clusterMode() : "OFF")
                    : "scheduler.gateTicks".equals(k) ? (bridgeGate != null ? bridgeGate.gateTicks() : 0L)
                    : "bridge.gated.size".equals(k) ? (gatedSessions != null ? gatedSessions.size() : null)
                    : "bridge.gated.evicted".equals(k) ? (gatedSessions != null ? gatedSessions.evictedCount() : null)
                    : "ussdUser.size".equals(k) ? (userProfiles != null ? userProfiles.size() : null)
                    : "adaptive.ewma".equals(k) ? ewmaSnap
                    : "map2map.armed".equals(k) ? m2mArmed
                    : "map2map.pending".equals(k) ? m2mPending
                    : "map2map.gatedDuringHop".equals(k) ? m2mGated
                    : "map2map.timeoutAfterBridge".equals(k) ? m2mAfterBridge
                    : "scheduler.map2mapExpired".equals(k)
                    ? (bridgeGate != null ? bridgeGate.map2mapExpired() : 0L)
                    : m.get(k);
            if (v != null) {
                sb.append(esc(k)).append(" = ").append(esc(String.valueOf(v))).append('\n');
            }
        }
        sb.append("</pre></details></div>");
        return HttpReply.html(sb.toString());
    }

    /** Blocker chains can be long; the card shows a prefix, status.json keeps the full chain. */
    private static String shortBlocker(String blocker) {
        String oneLine = blocker.replace('\n', ' ');
        return oneLine.length() <= 160 ? oneLine : oneLine.substring(0, 157) + "...";
    }

    private static String metricCard(String title, String value, String detail) {
        String v = value == null ? "—" : value;
        boolean longValue = v.length() > 10;
        return "<div class=\"metric-card min-w-0 overflow-hidden rounded-lg border border-ink-line bg-ink-panel/90 p-4\">"
                + "<h3 class=\"text-[0.7rem] font-medium uppercase tracking-[0.18em] text-ink-mute\">"
                + esc(title) + "</h3>"
                + "<p class=\"metric-card-value mt-2 font-mono font-medium tabular-nums text-signal"
                + (longValue ? " metric-card-value--long" : "")
                + "\" title=\"" + esc(v) + "\">"
                + esc(v) + "</p>"
                + "<p class=\"metric-card-detail mt-1 font-mono text-xs text-ink-mute\">"
                + esc(detail) + "</p>"
                + "</div>";
    }

    public HttpReply statusJson() {
        Map<String, Object> m = new LinkedHashMap<>(monitorFeedMap());
        m.put("sessions", store.size());
        m.put("bridge.enabled", config.bridgeEnabled());
        m.put("bridge.count", bridge.bridgeCount());
        m.put("bridge.recover", bridge.recoverCount());
        m.put("bridge.zombieDrop", bridge.zombieDrop());
        m.put("bridge.asyncGateMs", config.asyncGateTimeoutMs());
        m.put("adaptive.ewma", adaptive.snapshot());
        m.put("adaptive.floorMs", AdaptiveTimeout.FLOOR_MS);
        m.put("adaptive.msisdnProfiles", adaptive.msisdnProfileSize());
        if (bridgeGate != null) {
            m.put("scheduler.gateTicks", bridgeGate.gateTicks());
            m.put("scheduler.gateExpired", bridgeGate.gateExpired());
            m.put("scheduler.reclaimCount", bridgeGate.reclaimCount());
            m.put("scheduler.gateTickMs", bridgeGate.configuredGateTickMs());
            m.put("scheduler.sriExpired", bridgeGate.sriExpired());
            m.put("scheduler.map2mapExpired", bridgeGate.map2mapExpired());
            m.put("scheduler.hlrProxyExpired", bridgeGate.hlrProxyExpired());
        }
        if (asPull != null) {
            m.put("as.circuitOpenRejects", asPull.openRejects());
        }
        if (saga != null) {
            m.put("saga.niFail", saga.niFailCount());
            m.put("saga.pullFail", saga.pullFailCount());
        }
        if (map2MapTelemetry != null) {
            int pending = pendingMap2Map != null ? pendingMap2Map.size() : 0;
            m.putAll(map2MapTelemetry.snapshot(pending));
        }
        if (gatedAsNotify != null) {
            m.put("gated.asPushed", gatedAsNotify.pushed());
            m.put("gated.asSkipped", gatedAsNotify.skipped());
        }
        if (cdrFileLedger != null) {
            // File ledger health — the SoT for the CDR page. A non-zero dropped count means
            // the ring overflowed (file still has every line; only the in-memory view is short).
            m.put("cdr.file.recentEvents", cdrFileLedger.size());
            m.put("cdr.file.dropped", cdrFileLedger.droppedCount());
            m.put("cdr.file.warmed", cdrFileLedger.warmedCount());
        }
        if (cdrClickHouse != null) {
            m.putAll(cdrClickHouse.status());
        }
        if (clusterBootstrap != null) {
            // Feature-flagged app cluster (REPL_SYNC Profile CMP). OFF by default; when
            // enabled=true but the ISPN API mismatches, cluster.active=false + cluster.blocker.
            m.putAll(clusterBootstrap.status());
        }
        return HttpReply.json(200, m);
    }

    private Map<String, String> cdrPageVars(Map<String, String> query, AdminAuthService.Principal who) {
        String msisdn = query == null ? "" : query.getOrDefault("msisdn", "");
        String corr = query == null ? "" : query.getOrDefault("corr", "");
        String status = query == null ? "" : query.getOrDefault("status", "");
        int limit = CdrService.clampLimit(query == null ? null : query.get("limit"));
        String rows = cdrRowsHtml(msisdn, corr, status, limit, who);
        Map<String, String> m = new LinkedHashMap<>();
        m.put("{{ROWS}}", rows);
        m.put("{{MSISDN}}", esc(msisdn == null ? "" : msisdn));
        m.put("{{CORR}}", esc(corr == null ? "" : corr));
        m.put("{{STATUS}}", esc(status == null ? "" : status));
        m.put("{{STATUS_OPTIONS}}", cdrStatusOptionsHtml(status));
        m.put("{{LIMIT}}", Integer.toString(limit));
        m.put("{{ROW_COUNT}}", Integer.toString(countCdrRowPairs(rows)));
        return m;
    }

    private HttpReply cdrRowsReply(Map<String, String> query, AdminAuthService.Principal who) {
        String msisdn = query == null ? null : query.get("msisdn");
        String corr = query == null ? null : query.get("corr");
        String status = query == null ? null : query.get("status");
        int limit = CdrService.clampLimit(query == null ? null : query.get("limit"));
        return HttpReply.html(cdrRowsHtml(msisdn, corr, status, limit, who))
                .withHeader("Vary", "HX-Request");
    }

    /**
     * CDR ledger rows for HTMX partial + shell seed. Columns mirror classic CDR IA
     * (when / corr / bridge phase / MSISDN / service code / result) plus greenfield
     * gate/EWMA in the expand panel. Status filter supports exact or {@code *} prefix
     * ({@code MAP2MAP_*}, {@code GATED*}).
     */
    private String cdrRowsHtml(String msisdn, String corr, String status, int limit,
                               AdminAuthService.Principal who) {
        String scope = who != null && who.isTenantScoped() ? who.tenantId() : null;
        StringBuilder sb = new StringBuilder();
        var rows = cdr.listRecords(limit, scope, msisdn, corr, status);
        if (rows.isEmpty()) {
            sb.append("<tr class=\"cdr-empty\"><td colspan=\"8\" class=\"px-3 py-6 text-ink-mute\">")
                    .append("No CDR rows for this filter. Try MSISDN, correlation, status ")
                    .append("(e.g. MAP2MAP_* / GATED*), or raise limit.")
                    .append("</td></tr>");
            return sb.toString();
        }
        Map<String, List<CdrRecord>> timelineByCorr = new HashMap<>();
        int i = 0;
        for (CdrRecord r : rows) {
            String spine = CdrStatuses.ledgerSpineClass(r.phase, r.status);
            String rowId = "cdr-" + (r.id != null ? r.id : i);
            // Timeline from events_json (session ledger) — no N+1 same-corr list fetch.
            // Legacy multi-row tape still dual-reads ussd_cdr once per corr (cached).
            List<CdrRecord> timeline = timelineByCorr.computeIfAbsent(
                    r.correlationId == null ? "" : r.correlationId,
                    corrKey -> cdr.timelineFor(r, scope, CDR_TIMELINE_LIMIT));
            CdrSessionDigest.Digest dig = CdrSessionDigest.from(r, timeline);
            String asUssdSnip = CdrUssdSnippet.resolveForDisplay(
                    r.asUssd, dig.detailFields().get("asUssd"));
            CdrServiceStatuses.Outcome primary = CdrServiceStatuses.primaryOutcome(
                    r, dig.timelineOldestFirst());
            // Flat ledger status: prefer primary outcome so GATE_ARMED is not the hero chip
            // when END/CONTINUE/fail/hop already happened (rollup usually already did this).
            String displayStatus = primary.status();
            String displayChip = primary.cssClass();
            String displayHuman = primary.humanLabel();

            sb.append("<tr class=\"cdr-ledger-row\" data-cdr-row=\"")
                    .append(esc(rowId)).append("\">");
            sb.append("<td class=\"cdr-when px-3 py-2.5\">")
                    .append("<span class=\"cdr-spine ").append(spine).append("\" aria-hidden=\"true\"></span>")
                    .append("<button type=\"button\" class=\"cdr-open\" data-cdr-open=\"")
                    .append(esc(rowId)).append("\" aria-expanded=\"false\" title=\"Expand record\">")
                    .append("<time class=\"cdr-time\">").append(esc(formatCdrWhen(r.createdAt))).append("</time>")
                    .append("</button></td>");
            sb.append("<td class=\"px-3 py-2.5\"><code class=\"cdr-corr\" title=\"")
                    .append(esc(r.correlationId)).append("\">")
                    .append(esc(shortCorr(r.correlationId))).append("</code>");
            if (r.eventCount != null && r.eventCount > 1) {
                sb.append(" <span class=\"cdr-events-badge\" title=\"Milestones folded into this session\">")
                        .append("events=").append(r.eventCount).append("</span>");
            }
            sb.append("</td>");
            sb.append("<td class=\"px-3 py-2.5\"><span class=\"cdr-phase-chip ").append(spine).append("\">")
                    .append(esc(nullToDash(r.phase))).append("</span></td>");
            sb.append("<td class=\"px-3 py-2.5 cdr-msisdn\">").append(esc(nullToDash(r.msisdn))).append("</td>");
            sb.append("<td class=\"px-3 py-2.5\">").append(esc(nullToDash(r.shortCode))).append("</td>");
            sb.append("<td class=\"px-3 py-2.5\"><span class=\"cdr-status-chip ").append(displayChip)
                    .append("\" title=\"").append(esc(displayHuman)).append(" · ").append(esc(displayStatus))
                    .append("\">")
                    .append(esc(nullToDash(displayStatus))).append("</span></td>");
            sb.append("<td class=\"px-3 py-2.5 cdr-as-ussd\" title=\"")
                    .append(esc(asUssdSnip.isEmpty() ? "No AS USSD text" : asUssdSnip))
                    .append("\">");
            if (asUssdSnip.isEmpty()) {
                sb.append("<span class=\"cdr-as-ussd-empty\">—</span>");
            } else {
                sb.append("<code class=\"cdr-as-ussd-snip\">")
                        .append(esc(asUssdSnip)).append("</code>");
            }
            sb.append("</td>");
            sb.append("<td class=\"px-3 py-2.5 cdr-origin\">")
                    .append(esc(nullToDash(r.originationType))).append("</td>");
            sb.append("</tr>");

            // Expand: full-width card — AS hero + 6-hop spine + session keys always visible.
            // Advanced = raw pipe/timeline only (never the primary ops surface).
            // Stay open across HTMX polls via client sessionStorage — server emits hidden.
            sb.append("<tr class=\"cdr-detail hidden\" hidden data-cdr-detail=\"")
                    .append(esc(rowId)).append("\">")
                    .append("<td colspan=\"8\" class=\"cdr-detail-cell\">")
                    .append("<div class=\"cdr-detail-panel ink-panel\">");
            appendCdrPrimaryHero(sb, asUssdSnip, primary);
            appendCdrSixHopSpine(sb, dig, r);
            appendCdrMenuTape(sb, dig.timelineOldestFirst());
            appendCdrSessionKeys(sb, r, dig, asUssdSnip, displayHuman, displayStatus);
            appendCdrAdvancedRaw(sb, r, dig, dig.timelineOldestFirst());
            sb.append("<p class=\"cdr-gap-note\">Source: file ledger logs/ussd-cdr.log; ")
                    .append("6-hop spine folds the event tape (no new persist). ")
                    .append("AS USSD (~50) is the hero; GATE_ARMED is budget only. ")
                    .append("Multimenu: MS_DIGIT + CONTINUE gen= on menu tape; AS_DROP = dropped before MAP. ")
                    .append("Missing hops = SKIPPED. Slot 6 RED when AS text existed but MAP ")
                    .append("not sent to UE. Classic gaps: dialog ids · SCCP GT · IMSI/VLR.")
                    .append("</p>");
            sb.append("</div></td></tr>");
            i++;
        }
        return sb.toString();
    }

    /** Hero block: AS USSD snippet + outcome chip (never GATE_ARMED-as-title). */
    private static void appendCdrPrimaryHero(StringBuilder sb, String asUssdSnip,
                                             CdrServiceStatuses.Outcome primary) {
        sb.append("<div class=\"cdr-digest cdr-primary\" aria-label=\"AS USSD and outcome\">");
        sb.append("<p class=\"cdr-digest-title\">AS USSD · outcome</p>");
        sb.append("<div class=\"cdr-primary-row\">");
        if (asUssdSnip == null || asUssdSnip.isEmpty()) {
            sb.append("<p class=\"cdr-primary-ussd cdr-primary-ussd--empty\">No AS USSD text on this session</p>");
        } else {
            sb.append("<p class=\"cdr-primary-ussd\" title=\"").append(esc(asUssdSnip)).append("\">")
                    .append(esc(asUssdSnip)).append("</p>");
        }
        sb.append("<span class=\"cdr-status-chip ").append(esc(primary.cssClass()))
                .append("\" title=\"").append(esc(primary.status())).append("\">")
                .append(esc(primary.status())).append("</span>");
        sb.append("<span class=\"cdr-primary-human text-ink-mute\">")
                .append(esc(primary.humanLabel())).append("</span>");
        sb.append("</div></div>");
    }

    /** Fixed 6-hop spine — dense ops fold (services/timeline folded in). */
    private static void appendCdrSixHopSpine(StringBuilder sb, CdrSessionDigest.Digest dig,
                                             CdrRecord focus) {
        var steps = CdrSessionSpine.derive(dig, focus);
        sb.append("<div class=\"cdr-digest cdr-spine-journey\" aria-label=\"6-hop session spine\">");
        sb.append("<p class=\"cdr-digest-title\">Session spine · 6 hops</p>");
        sb.append("<ol class=\"cdr-hop-list\">");
        for (CdrSessionSpine.Step s : steps) {
            sb.append("<li class=\"cdr-hop ").append(esc(s.cssClass()))
                    .append("\" data-cdr-hop=\"").append(s.slot()).append("\">");
            sb.append("<span class=\"cdr-hop-num\" aria-hidden=\"true\">")
                    .append(s.slot()).append("</span>");
            sb.append("<div class=\"cdr-hop-body\">");
            sb.append("<div class=\"cdr-hop-head\">");
            sb.append("<span class=\"cdr-hop-label\">").append(esc(s.label())).append("</span>");
            if (s.whenUtc() != null && !s.whenUtc().isBlank()) {
                sb.append("<time class=\"cdr-hop-when\" datetime=\"\">")
                        .append(esc(s.whenUtc())).append("Z</time>");
            }
            sb.append("<span class=\"cdr-status-chip ").append(esc(s.chipClass()))
                    .append("\" title=\"").append(esc(s.resultLabel())).append("\">")
                    .append(esc(s.resultLabel())).append("</span>");
            sb.append("</div>");
            sb.append("<p class=\"cdr-hop-detail\" title=\"").append(esc(s.detail())).append("\">")
                    .append(esc(s.detail())).append("</p>");
            sb.append("</div></li>");
        }
        sb.append("</ol></div>");
    }

    /** Visible multimenu path from MS_DIGIT / CONTINUE tape (fold-only). */
    private static void appendCdrMenuTape(StringBuilder sb, List<CdrRecord> oldestFirst) {
        CdrMenuTape.Summary menu = CdrMenuTape.fromTimeline(oldestFirst);
        if (menu.steps().isEmpty()) {
            return;
        }
        sb.append("<div class=\"cdr-digest cdr-menu-tape\" aria-label=\"Multimenu tape\">");
        sb.append("<p class=\"cdr-digest-title\">Multimenu · digits / CONTINUE</p>");
        sb.append("<p class=\"cdr-menu-path\" title=\"").append(esc(menu.path())).append("\">")
                .append(esc(menu.path().isEmpty() ? "—" : menu.path())).append("</p>");
        sb.append("<p class=\"cdr-menu-meta text-ink-mute\">digits=").append(menu.digitCount())
                .append(" · continues=").append(menu.continueCount())
                .append(" · maxGen=").append(menu.maxGen())
                .append(menu.multimenu() ? " · multimenu" : "")
                .append("</p>");
        sb.append("<ol class=\"cdr-menu-steps\">");
        for (CdrMenuTape.Step step : menu.steps()) {
            sb.append("<li><span class=\"cdr-menu-kind\">").append(esc(step.kind())).append("</span>");
            if (step.gen() > 0) {
                sb.append(" <code class=\"cdr-menu-gen\">gen=").append(step.gen()).append("</code>");
            }
            if (step.text() != null && !step.text().isBlank()) {
                sb.append(" <code class=\"cdr-menu-text\">").append(esc(step.text())).append("</code>");
            }
            sb.append("</li>");
        }
        sb.append("</ol></div>");
    }

    private static void appendCdrSessionKeys(StringBuilder sb, CdrRecord r,
                                             CdrSessionDigest.Digest dig, String asUssdSnip,
                                             String displayHuman, String displayStatus) {
        CdrMenuTape.Summary menu = CdrMenuTape.fromTimeline(dig.timelineOldestFirst());
        sb.append("<div class=\"cdr-digest cdr-record-box\" aria-label=\"This CDR record\">");
        sb.append("<p class=\"cdr-digest-title\">This session</p>");
        sb.append("<dl class=\"cdr-detail-grid cdr-session-grid\">");
        cdrDetailItem(sb, "Correlation", r.correlationId);
        cdrDetailItem(sb, "Phase (bridge)", r.phase);
        cdrDetailItem(sb, "Outcome", displayHuman + " (" + displayStatus + ")");
        cdrDetailItem(sb, "Rolled status", r.status);
        cdrDetailItem(sb, "MSISDN", r.msisdn);
        cdrDetailItem(sb, "Short code", dig.shortCode() != null ? dig.shortCode() : r.shortCode);
        cdrDetailItem(sb, "Long / redirect", dig.longOrRedirect());
        cdrDetailItem(sb, "Dialed USSD", dig.dialed());
        if (menu.multimenu() || menu.digitCount() > 0 || menu.continueCount() > 0) {
            cdrDetailItem(sb, "Menu path", menu.path().isEmpty() ? null : menu.path());
            cdrDetailItem(sb, "Menu digits", Integer.toString(menu.digitCount()));
            cdrDetailItem(sb, "Menu continues", Integer.toString(menu.continueCount()));
            cdrDetailItem(sb, "Menu max gen", menu.maxGen() > 0 ? Integer.toString(menu.maxGen()) : null);
        }
        String hopText = dig.detailFields().get("hopOutcome");
        cdrDetailItem(sb, "Hop outcome", hopText);
        String hopGt = dig.detailFields().get("hopGt");
        if (hopGt != null) {
            cdrDetailItem(sb, "Hop GT", hopGt
                    + (dig.detailFields().get("hopSsn") != null
                    ? " ssn=" + dig.detailFields().get("hopSsn") : ""));
        }
        String asUrl = dig.detailFields().get("asUrl");
        if (asUrl != null) {
            cdrDetailItem(sb, "AS URL", asUrl);
        }
        cdrAnswerItem(sb, "Upper HLR / hop sent?", dig.upperHlrSent());
        cdrAnswerItem(sb, "HLR / hop response?", dig.hlrResponse());
        cdrAnswerItem(sb, "Sent to AS?", dig.asNotifySent());
        cdrAnswerItem(sb, "AS response?", dig.asResponse());
        cdrDetailItem(sb, "AS ussdString", asUssdSnip.isEmpty() ? null : asUssdSnip);
        cdrDetailItem(sb, "Gate ms", dig.gateMs() == null ? null : dig.gateMs() + " ms");
        cdrDetailItem(sb, "Observed EWMA ms",
                dig.observedEwmaMs() == null ? null : dig.observedEwmaMs() + " ms");
        cdrDetailItem(sb, "Origination", r.originationType);
        cdrDetailItem(sb, "Network id", r.networkId == null ? null : Integer.toString(r.networkId));
        cdrDetailItem(sb, "Tenant", r.tenantId);
        cdrDetailItem(sb, "Events folded",
                r.eventCount == null ? null : Integer.toString(r.eventCount));
        cdrDetailItem(sb, "Started at", r.startedAt == null ? null : r.startedAt.toString());
        cdrDetailItem(sb, "Updated at", r.updatedAt == null
                ? (r.createdAt == null ? null : r.createdAt.toString())
                : r.updatedAt.toString());
        sb.append("</dl></div>");
    }

    /**
     * Raw pipe + machine timeline only — optional/collapsed.
     * Ops fields (phase, hop GT, AS URL, plane answers) live in the visible
     * session grid / 6-hop spine, not buried here.
     */
    private static void appendCdrAdvancedRaw(StringBuilder sb, CdrRecord focus,
                                             CdrSessionDigest.Digest dig,
                                             List<CdrRecord> oldestFirst) {
        // data-cdr-advanced ties open state to sessionStorage across HTMX polls.
        sb.append("<details class=\"cdr-advanced\" data-cdr-advanced=\"1\">");
        sb.append("<summary>Advanced · raw pipe / event tape</summary>");
        sb.append("<div class=\"cdr-advanced-body\">");
        sb.append("<p class=\"cdr-advanced-label\">Rolled detail (pipe)</p>");
        // Full-width <pre>: one field per line at '|' — never grid dd + overflow-wrap:anywhere
        // (that mid-word-breaks Bridge / note / gateBudget and looks like a broken layout).
        sb.append("<pre class=\"cdr-pipe-block\" translate=\"no\">");
        sb.append(esc(formatCdrPipeLines(focus == null ? null : focus.detail)));
        sb.append("</pre>");
        if (dig != null) {
            String asUrl = dig.detailFields().get("asUrl");
            if (asUrl != null) {
                sb.append("<p class=\"cdr-advanced-label\">AS URL (raw)</p>");
                sb.append("<pre class=\"cdr-pipe-block cdr-pipe-block--url\" translate=\"no\">")
                        .append(esc(asUrl)).append("</pre>");
            }
        }
        if (oldestFirst != null && !oldestFirst.isEmpty()) {
            sb.append("<p class=\"cdr-advanced-label\">Event tape</p>");
            sb.append("<ol class=\"cdr-timeline-list cdr-timeline-raw\">");
            for (CdrRecord t : oldestFirst) {
                if (t == null) {
                    continue;
                }
                String human = CdrServiceStatuses.humanStatus(t.status);
                String summary = CdrServiceStatuses.timelineSummary(t);
                sb.append("<li><span class=\"cdr-timeline-when\">")
                        .append(esc(formatCdrWhen(t.createdAt))).append("</span> ")
                        .append("<code>").append(esc(nullToDash(t.status))).append("</code>")
                        .append(" <span class=\"cdr-timeline-meta\">")
                        .append(esc(human)).append("</span>");
                if (summary != null && !summary.isBlank()) {
                    sb.append(" <span class=\"cdr-timeline-detail\" title=\"")
                            .append(esc(summary)).append("\">")
                            .append(esc(clip(summary, 96))).append("</span>");
                }
                sb.append("</li>");
            }
            sb.append("</ol>");
        }
        sb.append("</div></details>");
    }

    /** Split pipe detail on '|' into one key=value per line for readable Advanced. */
    private static String formatCdrPipeLines(String detail) {
        if (detail == null || detail.isBlank()) {
            return "—";
        }
        String d = detail.trim();
        if (!d.contains("|")) {
            return d;
        }
        StringBuilder out = new StringBuilder(d.length() + 16);
        int start = 0;
        for (int i = 0; i < d.length(); i++) {
            if (d.charAt(i) == '|') {
                if (out.length() > 0) {
                    out.append('\n');
                }
                out.append(d, start, i);
                start = i + 1;
            }
        }
        if (start < d.length()) {
            if (out.length() > 0) {
                out.append('\n');
            }
            out.append(d, start, d.length());
        }
        return out.toString();
    }

    private static void cdrAnswerItem(StringBuilder sb, String label, CdrSessionDigest.Answer a) {
        if (a == null) {
            cdrDetailItem(sb, label, null);
            return;
        }
        String v = a.value();
        if (a.evidence() != null && !a.evidence().isBlank()) {
            v = v + " · " + a.evidence();
        }
        cdrDetailItem(sb, label, v);
    }

    private static String cdrStatusOptionsHtml(String selected) {
        String sel = selected == null ? "" : selected.trim();
        StringBuilder sb = new StringBuilder();
        for (CdrStatuses.StatusPreset p : CdrStatuses.ADMIN_PRESETS) {
            sb.append("<option value=\"").append(esc(p.value())).append('"');
            if (sel.equals(p.value())) {
                sb.append(" selected");
            }
            sb.append('>').append(esc(p.label())).append("</option>");
        }
        // Free-typed value not in presets — keep it selectable.
        boolean known = false;
        for (CdrStatuses.StatusPreset p : CdrStatuses.ADMIN_PRESETS) {
            if (sel.equals(p.value())) {
                known = true;
                break;
            }
        }
        if (!sel.isEmpty() && !known) {
            sb.append("<option value=\"").append(esc(sel)).append("\" selected>")
                    .append(esc(sel)).append("</option>");
        }
        return sb.toString();
    }

    private static void cdrDetailItem(StringBuilder sb, String label, String value) {
        sb.append("<div><dt>").append(esc(label)).append("</dt><dd>")
                .append(esc(nullToDash(value))).append("</dd></div>");
    }

    private static String formatCdrWhen(java.time.Instant at) {
        if (at == null) return "—";
        return at.toString().replace('T', ' ').replace("Z", " Z");
    }

    private static String shortCorr(String corr) {
        if (corr == null || corr.isBlank()) return "—";
        if (corr.length() <= 14) return corr;
        return corr.substring(0, 8) + "…" + corr.substring(corr.length() - 4);
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        if (s.length() <= max) return s;
        return s.substring(0, Math.max(0, max - 1)) + "…";
    }

    private static String nullToDash(String s) {
        return s == null || s.isBlank() ? "—" : s;
    }

    private static String cdrSpineClass(String phase) {
        return CdrStatuses.ledgerSpineClass(phase, null);
    }

    private static String cdrStatusChipClass(String phase, String status) {
        return CdrStatuses.ledgerChipClass(phase, status);
    }

    /** Count summary rows (not expand rows) for the seeded {{ROW_COUNT}} badge. */
    private static int countCdrRowPairs(String rowsHtml) {
        if (rowsHtml == null || rowsHtml.contains("cdr-empty")) return 0;
        int n = 0;
        int from = 0;
        while (true) {
            int i = rowsHtml.indexOf("cdr-ledger-row", from);
            if (i < 0) break;
            n++;
            from = i + 14;
        }
        return n;
    }

    private HttpReply serveFile(String relative) {
        Path[] roots = {
                Path.of("app/html"),
                Path.of("dist/app/html"),
                Path.of("../app/html")
        };
        for (Path root : roots) {
            Path f = root.resolve(relative).normalize();
            if (Files.isRegularFile(f)) {
                try {
                    byte[] bytes = Files.readAllBytes(f);
                    String ct = relative.endsWith(".js") ? "application/javascript"
                            : relative.endsWith(".css") ? "text/css"
                            : "text/html; charset=utf-8";
                    return new HttpReply(200, ct, bytes, Map.of());
                } catch (IOException e) {
                    return HttpReply.text(500, "read error");
                }
            }
        }
        return HttpReply.text(404, "not found: " + relative);
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
