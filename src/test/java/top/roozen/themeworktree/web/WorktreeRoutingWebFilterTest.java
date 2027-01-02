package top.roozen.themeworktree.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.server.context.ServerSecurityContextRepository;
import org.springframework.security.web.server.context.WebSessionServerSecurityContextRepository;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.SystemSetting;
import run.halo.app.theme.router.ModelConst;
import top.roozen.themeworktree.config.WorktreePluginSettings;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.core.ThemeContextBridge;
import top.roozen.themeworktree.core.WorktreeHostPolicy;
import top.roozen.themeworktree.core.WorktreeRegistry;
import top.roozen.themeworktree.extension.ThemeWorktree;

class WorktreeRoutingWebFilterTest {

    @SuppressWarnings("unchecked")
    private WorktreeHostPolicy createHostPolicy(RoleService roleService, boolean disableThemePreview) {
        var client = mock(ReactiveExtensionClient.class);
        var cm = new ConfigMap();
        cm.setData(Map.of(
            SystemSetting.ThemeRouteRules.GROUP,
            "{\"disableThemePreview\":" + disableThemePreview + "}"
        ));
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG)).thenReturn(Mono.just(cm));
        ObjectProvider<ServerSecurityContextRepository> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(new WebSessionServerSecurityContextRepository());
        return new WorktreeHostPolicy(roleService, client, provider);
    }

    private ThemeWorktree buildReadyWorktree(String slug, Path dir) {
        var wt = new ThemeWorktree();
        var meta = new Metadata();
        meta.setName("wt-theme-demo-" + slug);
        wt.setMetadata(meta);
        var spec = new ThemeWorktree.Spec();
        spec.setSlug(slug);
        spec.setBaseThemeName("theme-demo");
        spec.setWorktreePath(dir.toString());
        spec.setEnabled(true);
        spec.setUiPluginOverride(true);
        wt.setSpec(spec);
        var status = new ThemeWorktree.Status();
        status.setShadowThemeName("wt-theme-demo-" + slug);
        status.setPhase(ThemeWorktree.Phase.READY);
        status.setHasTemplates(true);
        wt.setStatus(status);
        return wt;
    }

    @Test
    void respectsPriorityHeaderOverSubdomainOverCookie(@TempDir Path tempDir) {
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(
            buildReadyWorktree("hdr", tempDir),
            buildReadyWorktree("sub", tempDir),
            buildReadyWorktree("ck", tempDir)
        ));
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(WorktreePluginSettings.defaults()));
        var filter = new WorktreeRoutingWebFilter(
            settingsService, createHostPolicy(mock(RoleService.class), false), registry, mock(ThemeContextBridge.class)
        );
        var settings = WorktreePluginSettings.defaults();

        var allThree = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://sub.localhost:8090/")
                .header("Host", "sub.localhost:8090")
                .header(WorktreeRoutingWebFilter.HEADER_WORKTREE, "hdr")
                .cookie(new HttpCookie(WorktreeRoutingWebFilter.COOKIE_WORKTREE, "ck"))
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        assertThat(filter.resolveWorktree(allThree, settings))
            .isPresent()
            .get()
            .extracting(ResolvedWorktreeContext::source, c -> c.worktree().slug())
            .containsExactly(ResolvedWorktreeContext.MatchSource.HEADER, "hdr");

        var subAndCookie = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://sub.localhost:8090/")
                .header("Host", "sub.localhost:8090")
                .cookie(new HttpCookie(WorktreeRoutingWebFilter.COOKIE_WORKTREE, "ck"))
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        assertThat(filter.resolveWorktree(subAndCookie, settings))
            .isPresent()
            .get()
            .extracting(ResolvedWorktreeContext::source, c -> c.worktree().slug())
            .containsExactly(ResolvedWorktreeContext.MatchSource.SUBDOMAIN, "sub");
    }

    @Test
    void servesCookieSwitchRedirectAndFallsBackToPreviewThemeParam(@TempDir Path tempDir) throws IOException {
        Path assetsDir = Files.createDirectories(tempDir.resolve("templates").resolve("assets"));
        Files.writeString(assetsDir.resolve("test.js"), "/*wt*/");

        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(buildReadyWorktree("feat-a", tempDir)));

        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(WorktreePluginSettings.defaults()));
        var bridge = mock(ThemeContextBridge.class);
        when(bridge.isAvailable()).thenReturn(false);

        var filter = new WorktreeRoutingWebFilter(
            settingsService, createHostPolicy(mock(RoleService.class), false), registry, bridge
        );

        // 1. Cookie switch redirect strips __wt parameter
        var switchExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://localhost:8090/posts?__wt=feat-a&page=2")
                .header("Host", "localhost:8090")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        filter.filter(switchExchange, ex -> Mono.empty()).block();
        assertThat(switchExchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(switchExchange.getResponse().getHeaders().getFirst("Location")).isEqualTo("/posts?page=2");
        assertThat(switchExchange.getResponse().getCookies().getFirst(WorktreeRoutingWebFilter.COOKIE_WORKTREE))
            .isNotNull()
            .extracting(HttpCookie::getValue)
            .isEqualTo("feat-a");

        // 2. HTML request falls back to preview-theme param and disables cache
        AtomicReference<ServerWebExchange> captured = new AtomicReference<>();
        WebFilterChain chain = ex -> {
            captured.set(ex);
            return Mono.empty();
        };
        var pageExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://feat-a.localhost:8090/about")
                .header("Host", "feat-a.localhost:8090")
                .remoteAddress(new InetSocketAddress("172.17.0.1", 54321))
        );
        filter.filter(pageExchange, chain).block();
        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().getAttributes().get(ModelConst.NO_CACHE)).isEqualTo(Boolean.TRUE);
        assertThat(captured.get().getRequest().getQueryParams().getFirst("preview-theme"))
            .isEqualTo("wt-theme-demo-feat-a");

        // 3. Static asset interception serves file directly from worktree
        var assetExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://feat-a.localhost:8090/themes/theme-demo/assets/test.js")
                .header("Host", "feat-a.localhost:8090")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        filter.filter(assetExchange, ex -> Mono.error(new AssertionError("Should not reach chain"))).block();
        assertThat(assetExchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(assetExchange.getResponse().getHeaders().getFirst("X-Halo-Worktree-Served")).isEqualTo("true");
        assertThat(assetExchange.getResponse().getBodyAsString().block()).isEqualTo("/*wt*/");

        // 4. Clean URL reflection branch injects ThemeContext when bridge is available
        Object fakeCtx = new Object();
        when(bridge.isAvailable()).thenReturn(true);
        when(bridge.buildActiveContext("wt-theme-demo-feat-a", tempDir.toAbsolutePath().normalize(), "wt-feat-a"))
            .thenReturn(Optional.of(fakeCtx));
        var cleanExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://feat-a.localhost:8090/about")
                .header("Host", "feat-a.localhost:8090")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        filter.filter(cleanExchange, chain).block();
        assertThat(captured.get().getAttributes().get(ThemeContextBridge.THEME_CONTEXT_CLASS_NAME)).isSameAs(fakeCtx);

        // 5. URL-encoded asset filename serves cleanly; encoded traversal (%2e%2e) is rejected
        Files.writeString(assetsDir.resolve("my script.js"), "/*encoded*/");
        var encodedAssetExchange = MockServerWebExchange.from(
            MockServerHttpRequest.method(HttpMethod.GET, URI.create("http://feat-a.localhost:8090/themes/theme-demo/assets/my%20script.js"))
                .header("Host", "feat-a.localhost:8090")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        filter.filter(encodedAssetExchange, ex -> Mono.error(new AssertionError("Should serve encoded asset"))).block();
        assertThat(encodedAssetExchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(encodedAssetExchange.getResponse().getBodyAsString().block()).isEqualTo("/*encoded*/");

        assertThat(WorktreeRoutingWebFilter.decodeRelativePath("%2e%2e/secret.txt")).isNull();
        assertThat(WorktreeRoutingWebFilter.decodeRelativePath("foo%00bar.js")).isNull();
        assertThat(WorktreeRoutingWebFilter.decodeRelativePath("my%20script.js")).isEqualTo("my script.js");
    }

    @Test
    void disabledWorktreeBlocksSubdomainAndHeaderAndClearsCookie(@TempDir Path tempDir) {
        var disabled = buildReadyWorktree("paused", tempDir);
        disabled.getSpec().setEnabled(false);
        disabled.getStatus().setShadowThemeName(null);

        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(disabled));

        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(WorktreePluginSettings.defaults()));
        var filter = new WorktreeRoutingWebFilter(
            settingsService, createHostPolicy(mock(RoleService.class), false), registry, mock(ThemeContextBridge.class)
        );

        // 1. Subdomain returns 503 with disabled header and does not reach chain
        var subExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://paused.localhost:8090/")
                .header("Host", "paused.localhost:8090")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        filter.filter(subExchange, ex -> Mono.error(new AssertionError("Disabled subdomain must not reach chain"))).block();
        assertThat(subExchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(subExchange.getResponse().getHeaders().getFirst("X-Halo-Worktree-Disabled")).isEqualTo("true");
        assertThat(subExchange.getResponse().getBodyAsString().block()).contains("Worktree 已禁用");

        // 2. Header returns 503
        var hdrExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://localhost:8090/")
                .header("Host", "localhost:8090")
                .header(WorktreeRoutingWebFilter.HEADER_WORKTREE, "paused")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        filter.filter(hdrExchange, ex -> Mono.error(new AssertionError("Disabled header must not reach chain"))).block();
        assertThat(hdrExchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        // 3. Console path stays accessible even for disabled subdomain
        AtomicReference<Boolean> consoleReached = new AtomicReference<>(false);
        var consoleExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://paused.localhost:8090/console/theme-worktree")
                .header("Host", "paused.localhost:8090")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        filter.filter(consoleExchange, ex -> {
            consoleReached.set(true);
            return Mono.empty();
        }).block();
        assertThat(consoleReached.get()).isTrue();

        // 4. Stale cookie is expired and falls back to main site
        AtomicReference<Boolean> cookieFallbackReached = new AtomicReference<>(false);
        var cookieExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://localhost:8090/")
                .header("Host", "localhost:8090")
                .cookie(new HttpCookie(WorktreeRoutingWebFilter.COOKIE_WORKTREE, "paused"))
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        filter.filter(cookieExchange, ex -> {
            cookieFallbackReached.set(true);
            return Mono.empty();
        }).block();
        assertThat(cookieFallbackReached.get()).isTrue();
        var clearedCookie = cookieExchange.getResponse().getCookies().getFirst(WorktreeRoutingWebFilter.COOKIE_WORKTREE);
        assertThat(clearedCookie).isNotNull();
        assertThat(clearedCookie.getMaxAge().isZero()).isTrue();
    }

    @Test
    void unauthorizedRequestDoesNotInjectThemeContextRewriteQueryOrServeAssets(@TempDir Path tempDir) throws IOException {
        Path assetsDir = Files.createDirectories(tempDir.resolve("templates").resolve("assets"));
        Files.writeString(assetsDir.resolve("secret.js"), "/*wt-only*/");

        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(buildReadyWorktree("feat-a", tempDir)));

        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(WorktreePluginSettings.defaults()));
        var bridge = mock(ThemeContextBridge.class);
        when(bridge.isAvailable()).thenReturn(true);
        when(bridge.buildActiveContext("wt-theme-demo-feat-a", tempDir.toAbsolutePath().normalize(), "wt-feat-a"))
            .thenReturn(Optional.of(new Object()));

        var filter = new WorktreeRoutingWebFilter(
            settingsService, createHostPolicy(mock(RoleService.class), false), registry, bridge
        );

        // Forged localhost Host from public IP
        AtomicReference<ServerWebExchange> captured = new AtomicReference<>();
        var pageExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://feat-a.localhost:8090/about")
                .header("Host", "feat-a.localhost:8090")
                .remoteAddress(new InetSocketAddress("203.0.113.10", 54321))
        );
        filter.filter(pageExchange, ex -> {
            captured.set(ex);
            return Mono.empty();
        }).block();

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().getAttributes().get(ResolvedWorktreeContext.ALLOWED_ATTR)).isEqualTo(Boolean.FALSE);
        assertThat(captured.get().getAttributes().get(ThemeContextBridge.THEME_CONTEXT_CLASS_NAME)).isNull();
        assertThat(captured.get().getRequest().getQueryParams().getFirst("preview-theme")).isNull();

        // Worktree asset must NOT be served directly to unauthorized proxied-public client
        AtomicReference<Boolean> chainCalled = new AtomicReference<>(false);
        var assetExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://feat-a.localhost:8090/themes/theme-demo/assets/secret.js")
                .header("Host", "feat-a.localhost:8090")
                .header("X-Forwarded-For", "203.0.113.10, 172.17.0.1")
                .remoteAddress(new InetSocketAddress("172.17.0.1", 54321))
        );
        filter.filter(assetExchange, ex -> {
            chainCalled.set(true);
            return Mono.empty();
        }).block();
        assertThat(chainCalled.get()).isTrue();
        assertThat(assetExchange.getResponse().getHeaders().getFirst("X-Halo-Worktree-Served")).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void remoteAdminPreviewWorksWithSessionSecurityContext(@TempDir Path tempDir) {
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(buildReadyWorktree("feat-a", tempDir)));

        var settings = WorktreePluginSettings.defaults();
        settings.getSecurity().setAllowRemoteAdminPreview(true);
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settings));

        var roleService = mock(RoleService.class);
        when(roleService.contains(anyCollection(), eq(Set.of(WorktreeHostPolicy.PLUGIN_MANAGE_ROLE_NAME))))
            .thenAnswer(inv -> Mono.just(((Collection<String>) inv.getArgument(0)).contains("wt-admin")));
        when(roleService.contains(anyCollection(), eq(Set.of(WorktreeHostPolicy.THEME_MANAGE_ROLE_NAME))))
            .thenReturn(Mono.just(false));

        var bridge = mock(ThemeContextBridge.class);
        Object fakeCtx = new Object();
        when(bridge.isAvailable()).thenReturn(true);
        when(bridge.buildActiveContext("wt-theme-demo-feat-a", tempDir.toAbsolutePath().normalize(), "wt-feat-a"))
            .thenReturn(Optional.of(fakeCtx));

        var filter = new WorktreeRoutingWebFilter(
            settingsService, createHostPolicy(roleService, false), registry, bridge
        );

        var adminExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://blog.example.com/")
                .header("Host", "blog.example.com")
                .header(WorktreeRoutingWebFilter.HEADER_WORKTREE, "feat-a")
                .remoteAddress(new InetSocketAddress("203.0.113.50", 54321))
        );
        var auth = new UsernamePasswordAuthenticationToken(
            "alice", "n/a", List.of(new SimpleGrantedAuthority("ROLE_wt-admin")));
        adminExchange.getSession().block().getAttributes()
            .put(WebSessionServerSecurityContextRepository.DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME,
                new SecurityContextImpl(auth));

        AtomicReference<ServerWebExchange> captured = new AtomicReference<>();
        filter.filter(adminExchange, ex -> {
            captured.set(ex);
            return Mono.empty();
        }).block();

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().getAttributes().get(ResolvedWorktreeContext.ALLOWED_ATTR)).isEqualTo(Boolean.TRUE);
        assertThat(captured.get().getAttributes().get(ThemeContextBridge.THEME_CONTEXT_CLASS_NAME)).isSameAs(fakeCtx);
    }

    @Test
    void skipsOnlyExactSegmentsAndRoutesLookalikeFrontendPages(@TempDir Path tempDir) {
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(buildReadyWorktree("feat-a", tempDir)));
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(WorktreePluginSettings.defaults()));
        var filter = new WorktreeRoutingWebFilter(
            settingsService, createHostPolicy(mock(RoleService.class), false), registry, mock(ThemeContextBridge.class)
        );

        // Lookalike frontend pages must NOT be skipped
        for (String page : List.of("/api-guide", "/uc-work", "/login-story", "/console-guide", "/logout-notice")) {
            assertThat(filter.shouldSkipHtmlRouting(page))
                .as("Frontend page %s must be routed", page)
                .isFalse();
            AtomicReference<ServerWebExchange> captured = new AtomicReference<>();
            var ex = MockServerWebExchange.from(
                MockServerHttpRequest.get("http://feat-a.localhost:8090" + page)
                    .header("Host", "feat-a.localhost:8090")
                    .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
            );
            filter.filter(ex, e -> {
                captured.set(e);
                return Mono.empty();
            }).block();
            assertThat(captured.get().getRequest().getQueryParams().getFirst("preview-theme"))
                .as("Frontend page %s should receive preview-theme", page)
                .isEqualTo("wt-theme-demo-feat-a");
        }

        // Exact backend/auth/asset segments MUST be skipped
        for (String skip : List.of(
            "/api", "/api/v1", "/apis/x", "/uc", "/uc/profile",
            "/console", "/console/dashboard", "/login", "/login/oauth",
            "/logout", "/actuator/health", "/upload/a.png", "/webjars/x.js"
        )) {
            assertThat(filter.shouldSkipHtmlRouting(skip))
                .as("Path %s must be skipped", skip)
                .isTrue();
        }
    }

    @Test
    void sanitizesCookieRedirectSetsSecureOnHttpsAndUsesRelativeOriginOnUnavailable(@TempDir Path tempDir) {
        var disabled = buildReadyWorktree("paused", tempDir);
        disabled.getSpec().setEnabled(false);
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(
            buildReadyWorktree("feat-a", tempDir),
            disabled
        ));
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(WorktreePluginSettings.defaults()));
        var filter = new WorktreeRoutingWebFilter(
            settingsService, createHostPolicy(mock(RoleService.class), false), registry, mock(ThemeContextBridge.class)
        );

        // Open redirect prevention
        assertThat(WorktreeRoutingWebFilter.sanitizeRedirectPath("//evil.example/path")).isEqualTo("/evil.example/path");
        assertThat(WorktreeRoutingWebFilter.sanitizeRedirectPath("/\\evil.example/path")).isEqualTo("/evil.example/path");
        assertThat(WorktreeRoutingWebFilter.sanitizeRedirectPath("///foo")).isEqualTo("/foo");
        assertThat(WorktreeRoutingWebFilter.sanitizeRedirectPath("/posts")).isEqualTo("/posts");

        var redirectEx = MockServerWebExchange.from(
            MockServerHttpRequest.method(HttpMethod.GET, URI.create("https://localhost:8443//evil.example/x?__wt=feat-a&p=1"))
                .header("Host", "localhost:8443")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        filter.filter(redirectEx, e -> Mono.empty()).block();
        assertThat(redirectEx.getResponse().getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(redirectEx.getResponse().getHeaders().getFirst("Location")).isEqualTo("/evil.example/x?p=1");
        var cookie = redirectEx.getResponse().getCookies().getFirst(WorktreeRoutingWebFilter.COOKIE_WORKTREE);
        assertThat(cookie).isNotNull();
        assertThat(cookie.isSecure()).isTrue();

        // 503 unavailable page on non-subdomain host uses relative clear link instead of hardcoded localhost
        var unavailableEx = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://localhost:8090/")
                .header("Host", "localhost:8090")
                .header(WorktreeRoutingWebFilter.HEADER_WORKTREE, "paused")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        filter.filter(unavailableEx, e -> Mono.empty()).block();
        assertThat(unavailableEx.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(unavailableEx.getResponse().getBodyAsString().block())
            .contains("href=\"/?__wt=__clear__\"")
            .doesNotContain("://localhost:8090/");
    }

    @Test
    void fastSkipsBackendAndUploadPathsWithoutCallingSettingsOrHostPolicy(@TempDir Path tempDir) {
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(buildReadyWorktree("feat-a", tempDir)));
        var settingsService = mock(WorktreeSettingsService.class);
        var hostPolicy = mock(WorktreeHostPolicy.class);
        var filter = new WorktreeRoutingWebFilter(
            settingsService, hostPolicy, registry, mock(ThemeContextBridge.class)
        );

        for (String path : List.of("/apis/content.halo.run/v1alpha1/posts", "/console/dashboard", "/upload/a.png")) {
            var ex = MockServerWebExchange.from(
                MockServerHttpRequest.get("http://localhost:8090" + path)
                    .header("Host", "localhost:8090")
                    .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
            );
            filter.filter(ex, e -> Mono.empty()).block();
        }
        org.mockito.Mockito.verifyNoInteractions(settingsService, hostPolicy);
    }
}
