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
import org.springframework.lang.NonNull;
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

    private static final List<String> SKIP_HTML_PREFIXES = List.of(
        "/console", "/uc", "/apis", "/api", "/actuator", "/login", "/logout", "/themes/", "/upload/", "/webjars/"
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
        if (registry.listRoutable().isEmpty() && !hasSwitchQueryParam(exchange)) {
            return chain.filter(exchange);
        }
        return settingsService.getSettings()
            .flatMap(settings -> {
                if (!settings.getBasic().isEnabled()) {
                    return chain.filter(exchange);
                }
                return hostPolicy.isAllowed(exchange, settings)
                    .flatMap(allowed -> {
                        if (!allowed) {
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

        Optional<ResolvedWorktreeContext> resolvedOpt = resolveWorktree(exchange, settings);
        if (resolvedOpt.isEmpty()) {
            return chain.filter(exchange);
        }

        ResolvedWorktreeContext ctx = resolvedOpt.get();
        WorktreeRegistry.ResolvedWorktree wt = ctx.worktree();
        exchange.getAttributes().put(ResolvedWorktreeContext.EXCHANGE_ATTR, ctx);
        exchange.getAttributes().put(ModelConst.NO_CACHE, Boolean.TRUE);

        String rawPath = exchange.getRequest().getURI().getRawPath();
        String path = rawPath != null ? rawPath : "/";

        // Intercept theme assets & ui-plugin assets directly from the worktree directory
        Mono<Boolean> assetServed = tryServeWorktreeAsset(exchange, path, wt, settings);
        return assetServed.flatMap(served -> {
            if (Boolean.TRUE.equals(served)) {
                return Mono.empty();
            }
            if (shouldSkipHtmlRouting(path)) {
                return chain.filter(exchange);
            }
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
        var routing = settings.getRouting();

        // 1. Header routing (highest priority)
        if (routing.isHeaderEnabled()) {
            String headerSlug = exchange.getRequest().getHeaders().getFirst(HEADER_WORKTREE);
            if (StringUtils.isNotBlank(headerSlug)) {
                return registry.findRoutableBySlug(headerSlug)
                    .map(wt -> new ResolvedWorktreeContext(wt, ResolvedWorktreeContext.MatchSource.HEADER));
            }
        }

        // 2. Subdomain routing (<slug>.localhost)
        if (routing.isSubdomainEnabled()) {
            String host = WorktreeHostPolicy.extractHost(exchange);
            String subSlug = WorktreeHostPolicy.extractLocalhostSubdomainSlug(host);
            if (StringUtils.isNotBlank(subSlug)) {
                return registry.findRoutableBySlug(subSlug)
                    .map(wt -> new ResolvedWorktreeContext(wt, ResolvedWorktreeContext.MatchSource.SUBDOMAIN));
            }
        }

        // 3. Cookie routing
        if (routing.isCookieEnabled()) {
            HttpCookie cookie = exchange.getRequest().getCookies().getFirst(COOKIE_WORKTREE);
            if (cookie != null && StringUtils.isNotBlank(cookie.getValue())) {
                return registry.findRoutableBySlug(cookie.getValue())
                    .map(wt -> new ResolvedWorktreeContext(wt, ResolvedWorktreeContext.MatchSource.COOKIE));
            }
        }

        return Optional.empty();
    }

    private Mono<Void> handleCookieSwitchRedirect(ServerWebExchange exchange) {
        String target = exchange.getRequest().getQueryParams().getFirst(QUERY_SWITCH_PARAM);
        ResponseCookie cookie;
        if (StringUtils.isBlank(target) || CLEAR_TOKEN.equalsIgnoreCase(target)) {
            cookie = ResponseCookie.from(COOKIE_WORKTREE, "")
                .path("/")
                .httpOnly(true)
                .sameSite("Lax")
                .maxAge(Duration.ZERO)
                .build();
        } else {
            String slug = target.trim().toLowerCase();
            if (registry.findRoutableBySlug(slug).isEmpty()) {
                cookie = ResponseCookie.from(COOKIE_WORKTREE, "")
                    .path("/")
                    .httpOnly(true)
                    .sameSite("Lax")
                    .maxAge(Duration.ZERO)
                    .build();
            } else {
                cookie = ResponseCookie.from(COOKIE_WORKTREE, slug)
                    .path("/")
                    .httpOnly(true)
                    .sameSite("Lax")
                    .maxAge(Duration.ofDays(7))
                    .build();
            }
        }

        URI cleanUri = UriComponentsBuilder.fromUri(exchange.getRequest().getURI())
            .replaceQueryParam(QUERY_SWITCH_PARAM)
            .build(true)
            .toUri();
        String location = StringUtils.defaultIfBlank(cleanUri.getRawPath(), "/")
            + (StringUtils.isNotBlank(cleanUri.getRawQuery()) ? "?" + cleanUri.getRawQuery() : "");

        var response = exchange.getResponse();
        response.addCookie(cookie);
        response.setStatusCode(HttpStatus.FOUND);
        response.getHeaders().set(HttpHeaders.LOCATION, location);
        response.getHeaders().setCacheControl(CacheControl.noStore());
        return response.setComplete();
    }

    private boolean hasSwitchQueryParam(ServerWebExchange exchange) {
        MultiValueMap<String, String> params = exchange.getRequest().getQueryParams();
        return params.containsKey(QUERY_SWITCH_PARAM);
    }

    private boolean shouldSkipHtmlRouting(String path) {
        for (String prefix : SKIP_HTML_PREFIXES) {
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
