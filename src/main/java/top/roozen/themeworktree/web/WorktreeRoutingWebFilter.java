package top.roozen.themeworktree.web;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.Ordered;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseCookie;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.jspecify.annotations.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.security.AdditionalWebFilter;
import run.halo.app.theme.router.ModelConst;
import top.roozen.themeworktree.config.WorktreePluginSettings;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.core.ThemeContextBridge;
import top.roozen.themeworktree.core.WorktreeHostPolicy;
import top.roozen.themeworktree.core.WorktreePathSecurity;
import top.roozen.themeworktree.core.WorktreeRegistry;

@Slf4j
@Component
@RequiredArgsConstructor
public class WorktreeRoutingWebFilter implements AdditionalWebFilter {

    public static final String HEADER_WORKTREE = "X-Halo-Worktree";
    public static final String COOKIE_WORKTREE = "HALO_WORKTREE";
    public static final String QUERY_SWITCH_PARAM = "__wt";
    public static final String CLEAR_TOKEN = "__clear__";
    public static final String PREVIEW_THEME_PARAM = "preview-theme";

    private static final Duration ASSET_IO_TIMEOUT = Duration.ofSeconds(5);

    private static final Pattern UI_PLUGIN_ASSET_PATTERN = Pattern.compile("^/themes/([^/]+)/ui-plugin/assets/(.+)$");
    private static final Pattern THEME_ASSET_PATTERN = Pattern.compile("^/themes/([^/]+)/assets/(.+)$");
    private static final Pattern THEME_SCREENSHOT_PATTERN = Pattern.compile("^/themes/([^/]+)/(screenshot\\.(?:png|jpe?g|webp))$");

    private static final List<String> SKIP_HTML_SEGMENTS = List.of(
        "/console", "/uc", "/apis", "/api", "/actuator", "/login", "/logout"
    );
    private static final List<String> SKIP_HTML_SUBTREE_PREFIXES = List.of(
        "/themes/", "/upload/", "/webjars/"
    );
    private static final List<String> FAST_SKIP_SEGMENTS = List.of(
        "/apis", "/api", "/console", "/uc", "/actuator"
    );
    private static final List<String> FAST_SKIP_PREFIXES = List.of(
        "/upload/", "/webjars/"
    );

    private final WorktreeSettingsService settingsService;
    private final WorktreeHostPolicy hostPolicy;
    private final WorktreeRegistry registry;
    private final ThemeContextBridge themeContextBridge;

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 50;
    }

    @Override
    @NonNull
    public Mono<Void> filter(@NonNull ServerWebExchange exchange, @NonNull WebFilterChain chain) {
        boolean isGetSwitch = HttpMethod.GET.equals(exchange.getRequest().getMethod()) && hasSwitchQueryParam(exchange);
        if (!isGetSwitch) {
            if (!registry.hasAnyRegistered()) {
                return chain.filter(exchange);
            }
            String rawPath = StringUtils.defaultIfBlank(exchange.getRequest().getURI().getRawPath(), "/");
            if (matchesBoundary(rawPath, FAST_SKIP_SEGMENTS, FAST_SKIP_PREFIXES)) {
                return chain.filter(exchange);
            }
        }
        return settingsService.getSettings()
            .flatMap(settings -> {
                if (!settings.getBasic().isEnabled()) {
                    return chain.filter(exchange);
                }
                return hostPolicy.isAllowed(exchange, settings)
                    .flatMap(allowed -> {
                        if (!allowed) {
                            // Mark explicitly disallowed so footer processor does not render widget either;
                            // never touch ThemeContext, query params, cookies or worktree assets here.
                            exchange.getAttributes().put(ResolvedWorktreeContext.ALLOWED_ATTR, Boolean.FALSE);
                            return chain.filter(exchange);
                        }
                        return handleAllowedRequest(exchange, chain, settings);
                    });
            });
    }

    private Mono<Void> handleAllowedRequest(
        ServerWebExchange exchange,
        WebFilterChain chain,
        WorktreePluginSettings settings
    ) {
        exchange.getAttributes().put(ResolvedWorktreeContext.ALLOWED_ATTR, Boolean.TRUE);
        if (HttpMethod.GET.equals(exchange.getRequest().getMethod()) && hasSwitchQueryParam(exchange)) {
            return handleCookieSwitchRedirect(exchange);
        }

        String rawPath = exchange.getRequest().getURI().getRawPath();
        String path = rawPath != null ? rawPath : "/";

        Optional<ResolvedWorktreeContext> matchedOpt = resolveAnyWorktree(exchange, settings);
        if (matchedOpt.isEmpty()) {
            // If a stale HALO_WORKTREE cookie points to a missing record, expire it cleanly
            clearStaleCookieIfNeeded(exchange, settings);
            return chain.filter(exchange);
        }

        ResolvedWorktreeContext ctx = matchedOpt.get();
        WorktreeRegistry.ResolvedWorktree wt = ctx.worktree();

        if (!wt.isRoutable()) {
            if (ctx.source() == ResolvedWorktreeContext.MatchSource.COOKIE) {
                ResponseCookie expired = ResponseCookie.from(COOKIE_WORKTREE, "")
                    .path("/")
                    .httpOnly(true)
                    .secure(isSecureRequest(exchange))
                    .sameSite("Lax")
                    .maxAge(Duration.ZERO)
                    .build();
                exchange.getResponse().addCookie(expired);
                return chain.filter(exchange);
            }
            if (!shouldSkipHtmlRouting(path)) {
                return renderUnavailableResponse(exchange, wt);
            }
            return chain.filter(exchange);
        }

        exchange.getAttributes().put(ResolvedWorktreeContext.EXCHANGE_ATTR, ctx);
        exchange.getAttributes().put(ModelConst.NO_CACHE, Boolean.TRUE);

        // Intercept theme assets & ui-plugin assets directly from the worktree directory
        Mono<Boolean> assetServed = tryServeWorktreeAsset(exchange, path, wt, settings);
        return assetServed.flatMap(served -> {
            if (Boolean.TRUE.equals(served)) {
                return Mono.empty();
            }
            if (shouldSkipHtmlRouting(path)) {
                return chain.filter(exchange);
            }
            exchange.getResponse().getHeaders().setCacheControl(CacheControl.noStore().mustRevalidate());
            // Prefer clean URL reflection via ThemeContext.builder() (active = true, unique shadow name)
            if (settings.getRouting().isCleanUrlReflectionEnabled() && themeContextBridge.isAvailable()) {
                Optional<Object> themeContext = themeContextBridge.buildActiveContext(
                    wt.shadowThemeName(),
                    wt.worktreePath(),
                    wt.version()
                );
                if (themeContext.isPresent()) {
                    exchange.getAttributes().put(ThemeContextBridge.THEME_CONTEXT_CLASS_NAME, themeContext.get());
                    return chain.filter(exchange);
                }
            }
            // Graceful fallback: append preview-theme=<shadowThemeName> query parameter
            ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                .uri(appendQueryParam(exchange.getRequest().getURI(), PREVIEW_THEME_PARAM, wt.shadowThemeName()))
                .build();
            return chain.filter(exchange.mutate().request(mutatedRequest).build());
        });
    }

    private void clearStaleCookieIfNeeded(ServerWebExchange exchange, WorktreePluginSettings settings) {
        if (!settings.getRouting().isCookieEnabled()) {
            return;
        }
        HttpCookie cookie = exchange.getRequest().getCookies().getFirst(COOKIE_WORKTREE);
        if (cookie != null && StringUtils.isNotBlank(cookie.getValue())
            && registry.findRoutableBySlug(cookie.getValue()).isEmpty()) {
            exchange.getResponse().addCookie(ResponseCookie.from(COOKIE_WORKTREE, "")
                .path("/")
                .httpOnly(true)
                .secure(isSecureRequest(exchange))
                .sameSite("Lax")
                .maxAge(Duration.ZERO)
                .build());
        }
    }

    private Mono<Void> renderUnavailableResponse(ServerWebExchange exchange, WorktreeRegistry.ResolvedWorktree wt) {
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        response.getHeaders().setCacheControl(CacheControl.noStore());
        response.getHeaders().setContentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8));
        if (!wt.enabled()) {
            response.getHeaders().set("X-Halo-Worktree-Disabled", "true");
        } else {
            response.getHeaders().set("X-Halo-Worktree-Phase", wt.phase().name());
        }

        URI reqUri = exchange.getRequest().getURI();
        String host = WorktreeHostPolicy.extractHost(exchange);
        String mainUrl;
        String consoleUrl;
        if (StringUtils.isNotBlank(WorktreeHostPolicy.extractLocalhostSubdomainSlug(host))) {
            String scheme = "https".equalsIgnoreCase(reqUri.getScheme()) ? "https" : "http";
            int port = reqUri.getPort();
            String portPart = port > 0 && port != 80 && port != 443 ? ":" + port : "";
            String baseOrigin = scheme + "://localhost" + portPart;
            mainUrl = baseOrigin + "/";
            consoleUrl = baseOrigin + "/console/theme-worktree";
        } else {
            mainUrl = "/?__wt=__clear__";
            consoleUrl = "/console/theme-worktree";
        }
        String safeMainUrl = escapeHtml(mainUrl);
        String safeConsoleUrl = escapeHtml(consoleUrl);

        String title = !wt.enabled() ? "Worktree 已禁用" : "Worktree 暂不可用";
        String reason = !wt.enabled()
            ? "该 Worktree 路由已在 Halo 后台禁用，当前已阻止访问预览。"
            : "当前状态为 " + escapeHtml(wt.phase().name()) + "，请确认模板目录已构建并重新同步。";
        String slug = escapeHtml(wt.slug());

        String html = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>%s - %s</title>
              <style>
                body { margin: 0; min-height: 100vh; display: grid; place-items: center; background: #f8fafc; color: #0f172a; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; padding: 20px; box-sizing: border-box; }
                .card { max-width: 440px; width: 100%%; background: #fff; border: 1px solid #e2e8f0; border-radius: 14px; padding: 28px; box-shadow: 0 10px 30px rgba(15, 23, 42, 0.06); }
                .badge { display: inline-block; font-size: 12px; font-weight: 600; color: #b45309; background: #fef3c7; border-radius: 999px; padding: 3px 10px; margin-bottom: 12px; font-family: ui-monospace, monospace; }
                h1 { margin: 0 0 8px; font-size: 20px; }
                p { margin: 0 0 20px; font-size: 14px; line-height: 1.6; color: #475569; }
                .actions { display: flex; flex-wrap: wrap; gap: 10px; }
                a { text-decoration: none; font-size: 13px; font-weight: 600; padding: 9px 14px; border-radius: 8px; }
                .primary { background: #0f172a; color: #fff; }
                .secondary { background: #f1f5f9; color: #0f172a; border: 1px solid #cbd5e1; }
                @media (prefers-color-scheme: dark) {
                  body { background: #0b1120; color: #f8fafc; }
                  .card { background: #111827; border-color: #1f2937; box-shadow: none; }
                  p { color: #94a3b8; }
                  .primary { background: #f8fafc; color: #0f172a; }
                  .secondary { background: #1f2937; color: #f8fafc; border-color: #374151; }
                }
              </style>
            </head>
            <body>
              <div class="card">
                <div class="badge">WT: %s</div>
                <h1>%s</h1>
                <p>%s</p>
                <div class="actions">
                  <a class="primary" href="%s">返回主站预览</a>
                  <a class="secondary" href="%s">前往 Worktree 管理</a>
                </div>
              </div>
            </body>
            </html>
            """.formatted(title, slug, slug, title, reason, safeMainUrl, safeConsoleUrl);

        if (HttpMethod.HEAD.equals(exchange.getRequest().getMethod())) {
            return response.setComplete();
        }
        DataBuffer buffer = response.bufferFactory().wrap(html.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    private static String escapeHtml(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;");
    }

    private Mono<Boolean> tryServeWorktreeAsset(
        ServerWebExchange exchange,
        String rawPath,
        WorktreeRegistry.ResolvedWorktree wt,
        WorktreePluginSettings settings
    ) {
        if (!HttpMethod.GET.equals(exchange.getRequest().getMethod())
            && !HttpMethod.HEAD.equals(exchange.getRequest().getMethod())) {
            return Mono.just(false);
        }

        Matcher uiMatcher = UI_PLUGIN_ASSET_PATTERN.matcher(rawPath);
        if (uiMatcher.matches()) {
            String requestedTheme = uiMatcher.group(1);
            String rel = uiMatcher.group(2);
            if (!settings.getRouting().isUiPluginRoutingEnabled() || !wt.uiPluginOverride()) {
                return Mono.just(false);
            }
            if (!requestedTheme.equals(wt.baseThemeName()) && !requestedTheme.equals(wt.shadowThemeName())) {
                return Mono.just(false);
            }
            Path uiDistRoot = wt.worktreePath().resolve("ui-plugin").resolve("dist");
            return serveIfPresent(exchange, uiDistRoot, rel);
        }

        Matcher assetMatcher = THEME_ASSET_PATTERN.matcher(rawPath);
        if (assetMatcher.matches()) {
            String requestedTheme = assetMatcher.group(1);
            String rel = assetMatcher.group(2);
            if (!requestedTheme.equals(wt.baseThemeName()) && !requestedTheme.equals(wt.shadowThemeName())) {
                return Mono.just(false);
            }
            Path assetsRoot = wt.worktreePath().resolve("templates").resolve("assets");
            return serveIfPresent(exchange, assetsRoot, rel);
        }

        Matcher screenshotMatcher = THEME_SCREENSHOT_PATTERN.matcher(rawPath);
        if (screenshotMatcher.matches()) {
            String requestedTheme = screenshotMatcher.group(1);
            String fileName = screenshotMatcher.group(2);
            if (!requestedTheme.equals(wt.baseThemeName()) && !requestedTheme.equals(wt.shadowThemeName())) {
                return Mono.just(false);
            }
            return serveIfPresent(exchange, wt.worktreePath(), fileName);
        }

        return Mono.just(false);
    }

    private Mono<Boolean> serveIfPresent(ServerWebExchange exchange, Path rootDir, String rawRelativePath) {
        String decodedPath = decodeRelativePath(rawRelativePath);
        if (decodedPath == null) {
            return Mono.just(false);
        }

        // Offload filesystem resolution & readability checks off Netty event loop
        return Mono.fromCallable(() -> WorktreePathSecurity.resolveSafeChild(rootDir, decodedPath)
                .filter(file -> Files.isRegularFile(file) && Files.isReadable(file)))
            .subscribeOn(Schedulers.boundedElastic())
            .timeout(ASSET_IO_TIMEOUT)
            .onErrorReturn(Optional.empty())
            .flatMap(fileOpt -> {
                if (fileOpt.isEmpty()) {
                    return Mono.just(false);
                }
                Path file = fileOpt.get();
                var response = exchange.getResponse();
                response.setStatusCode(HttpStatus.OK);
                response.getHeaders().setCacheControl(CacheControl.noStore());
                response.getHeaders().set("X-Halo-Worktree-Served", "true");
                MediaType mediaType = MediaTypeFactory.getMediaType(file.getFileName().toString())
                    .orElse(MediaType.APPLICATION_OCTET_STREAM);
                response.getHeaders().setContentType(mediaType);

                if (HttpMethod.HEAD.equals(exchange.getRequest().getMethod())) {
                    return response.setComplete().thenReturn(true);
                }
                Flux<DataBuffer> body = DataBufferUtils.read(
                    new FileSystemResource(file),
                    response.bufferFactory(),
                    8192
                );
                return response.writeWith(body).thenReturn(true);
            });
    }

    static String decodeRelativePath(String rawRelativePath) {
        if (StringUtils.isBlank(rawRelativePath)) {
            return null;
        }
        String lower = rawRelativePath.toLowerCase();
        if (lower.contains("%00") || rawRelativePath.indexOf('\0') >= 0) {
            return null;
        }
        try {
            String decoded = URLDecoder.decode(rawRelativePath.replace("+", "%2B"), StandardCharsets.UTF_8);
            if (decoded.indexOf('\0') >= 0 || StringUtils.isBlank(decoded)) {
                return null;
            }
            // Reject encoded traversal even after decoding
            if (decoded.contains("..") || decoded.contains("\\")) {
                return null;
            }
            return decoded;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    Optional<ResolvedWorktreeContext> resolveWorktree(ServerWebExchange exchange, WorktreePluginSettings settings) {
        return resolveAnyWorktree(exchange, settings).filter(ctx -> ctx.worktree().isRoutable());
    }

    private Optional<ResolvedWorktreeContext> resolveAnyWorktree(
        ServerWebExchange exchange,
        WorktreePluginSettings settings
    ) {
        var routing = settings.getRouting();

        // 1. Header routing (highest priority)
        if (routing.isHeaderEnabled()) {
            String headerSlug = exchange.getRequest().getHeaders().getFirst(HEADER_WORKTREE);
            if (StringUtils.isNotBlank(headerSlug)) {
                return registry.findBySlug(headerSlug)
                    .map(wt -> new ResolvedWorktreeContext(wt, ResolvedWorktreeContext.MatchSource.HEADER));
            }
        }

        // 2. Subdomain routing (<slug>.localhost)
        if (routing.isSubdomainEnabled()) {
            String host = WorktreeHostPolicy.extractHost(exchange);
            String subSlug = WorktreeHostPolicy.extractLocalhostSubdomainSlug(host);
            if (StringUtils.isNotBlank(subSlug)) {
                return registry.findBySlug(subSlug)
                    .map(wt -> new ResolvedWorktreeContext(wt, ResolvedWorktreeContext.MatchSource.SUBDOMAIN));
            }
        }

        // 3. Cookie routing
        if (routing.isCookieEnabled()) {
            HttpCookie cookie = exchange.getRequest().getCookies().getFirst(COOKIE_WORKTREE);
            if (cookie != null && StringUtils.isNotBlank(cookie.getValue())) {
                return registry.findBySlug(cookie.getValue())
                    .map(wt -> new ResolvedWorktreeContext(wt, ResolvedWorktreeContext.MatchSource.COOKIE));
            }
        }

        return Optional.empty();
    }

    private Mono<Void> handleCookieSwitchRedirect(ServerWebExchange exchange) {
        String target = exchange.getRequest().getQueryParams().getFirst(QUERY_SWITCH_PARAM);
        boolean secure = isSecureRequest(exchange);
        ResponseCookie cookie;
        if (StringUtils.isBlank(target) || CLEAR_TOKEN.equalsIgnoreCase(target)) {
            cookie = ResponseCookie.from(COOKIE_WORKTREE, "")
                .path("/")
                .httpOnly(true)
                .secure(secure)
                .sameSite("Lax")
                .maxAge(Duration.ZERO)
                .build();
        } else {
            String slug = target.trim().toLowerCase();
            if (registry.findRoutableBySlug(slug).isEmpty()) {
                cookie = ResponseCookie.from(COOKIE_WORKTREE, "")
                    .path("/")
                    .httpOnly(true)
                    .secure(secure)
                    .sameSite("Lax")
                    .maxAge(Duration.ZERO)
                    .build();
            } else {
                cookie = ResponseCookie.from(COOKIE_WORKTREE, slug)
                    .path("/")
                    .httpOnly(true)
                    .secure(secure)
                    .sameSite("Lax")
                    .maxAge(Duration.ofDays(7))
                    .build();
            }
        }

        URI cleanUri = UriComponentsBuilder.fromUri(exchange.getRequest().getURI())
            .replaceQueryParam(QUERY_SWITCH_PARAM)
            .build(true)
            .toUri();
        String location = sanitizeRedirectPath(cleanUri.getRawPath())
            + (StringUtils.isNotBlank(cleanUri.getRawQuery()) ? "?" + cleanUri.getRawQuery() : "");

        var response = exchange.getResponse();
        response.addCookie(cookie);
        response.setStatusCode(HttpStatus.FOUND);
        response.getHeaders().set(HttpHeaders.LOCATION, location);
        response.getHeaders().setCacheControl(CacheControl.noStore());
        return response.setComplete();
    }

    static String sanitizeRedirectPath(String rawPath) {
        String p = StringUtils.defaultIfBlank(rawPath, "/");
        int idx = 0;
        while (idx < p.length() && (p.charAt(idx) == '/' || p.charAt(idx) == '\\')) {
            idx++;
        }
        return "/" + p.substring(idx);
    }

    private static boolean isSecureRequest(ServerWebExchange exchange) {
        String scheme = exchange.getRequest().getURI().getScheme();
        return "https".equalsIgnoreCase(scheme) || exchange.getRequest().getSslInfo() != null;
    }

    private boolean hasSwitchQueryParam(ServerWebExchange exchange) {
        MultiValueMap<String, String> params = exchange.getRequest().getQueryParams();
        return params.containsKey(QUERY_SWITCH_PARAM);
    }

    boolean shouldSkipHtmlRouting(String path) {
        return matchesBoundary(path, SKIP_HTML_SEGMENTS, SKIP_HTML_SUBTREE_PREFIXES);
    }

    private static boolean matchesBoundary(String path, List<String> exactSegments, List<String> subtreePrefixes) {
        if (StringUtils.isBlank(path)) {
            return false;
        }
        for (String seg : exactSegments) {
            if (path.equals(seg) || path.startsWith(seg + "/")) {
                return true;
            }
        }
        for (String prefix : subtreePrefixes) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private URI appendQueryParam(URI uri, String key, String value) {
        return UriComponentsBuilder.fromUri(uri)
            .replaceQueryParam(key, value)
            .build(true)
            .toUri();
    }
}
