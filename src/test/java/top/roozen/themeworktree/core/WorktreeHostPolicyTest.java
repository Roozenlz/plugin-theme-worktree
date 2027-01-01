package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.server.context.ServerSecurityContextRepository;
import org.springframework.security.web.server.context.WebSessionServerSecurityContextRepository;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.AnonymousUserConst;
import run.halo.app.infra.SystemSetting;
import top.roozen.themeworktree.config.WorktreePluginSettings;

class WorktreeHostPolicyTest {

    @SuppressWarnings("unchecked")
    private WorktreeHostPolicy createPolicy(
        RoleService roleService,
        ReactiveExtensionClient client,
        ServerSecurityContextRepository repository
    ) {
        ObjectProvider<ServerSecurityContextRepository> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(repository);
        return new WorktreeHostPolicy(roleService, client, provider);
    }

    private ReactiveExtensionClient clientWithDisableThemePreview(boolean disabled) {
        var client = mock(ReactiveExtensionClient.class);
        var cm = new ConfigMap();
        cm.setData(Map.of(
            SystemSetting.ThemeRouteRules.GROUP,
            "{\"disableThemePreview\":" + disabled + "}"
        ));
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG)).thenReturn(Mono.just(cm));
        return client;
    }

    private MockServerWebExchange exchangeWithRemote(String url, String hostHeader, String remoteIp) {
        return MockServerWebExchange.from(
            MockServerHttpRequest.get(url)
                .header("Host", hostHeader)
                .remoteAddress(new InetSocketAddress(remoteIp, 54321))
        );
    }

    private Authentication authForSubject(String subject) {
        return switch (subject) {
            case "super" -> new UsernamePasswordAuthenticationToken(
                "admin", "n/a", List.of(new SimpleGrantedAuthority("ROLE_super-role")));
            case "plugin-manager" -> new UsernamePasswordAuthenticationToken(
                "wt-user", "n/a", List.of(new SimpleGrantedAuthority("ROLE_custom-wt-role")));
            case "theme-manager" -> new UsernamePasswordAuthenticationToken(
                "theme-user", "n/a", List.of(new SimpleGrantedAuthority("ROLE_custom-theme-role")));
            case "regular" -> new UsernamePasswordAuthenticationToken(
                "member", "n/a", List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
            case "anonymous" -> new AnonymousAuthenticationToken(
                "key", AnonymousUserConst.PRINCIPAL, List.of(new SimpleGrantedAuthority("ROLE_anonymous")));
            default -> throw new IllegalArgumentException("Unknown subject: " + subject);
        };
    }

    private RoleService mockRoleService() {
        var roleService = mock(RoleService.class);
        when(roleService.contains(anyCollection(), eq(Set.of(WorktreeHostPolicy.PLUGIN_MANAGE_ROLE_NAME))))
            .thenAnswer(inv -> {
                Collection<String> source = inv.getArgument(0);
                return Mono.just(source.contains("custom-wt-role")
                    || source.contains(WorktreeHostPolicy.PLUGIN_MANAGE_ROLE_NAME));
            });
        when(roleService.contains(anyCollection(), eq(Set.of(WorktreeHostPolicy.THEME_MANAGE_ROLE_NAME))))
            .thenAnswer(inv -> {
                Collection<String> source = inv.getArgument(0);
                return Mono.just(source.contains("custom-theme-role")
                    || source.contains(WorktreeHostPolicy.THEME_MANAGE_ROLE_NAME));
            });
        return roleService;
    }

    @Test
    void extractsLocalhostSubdomainSlug() {
        assertThat(WorktreeHostPolicy.extractLocalhostSubdomainSlug("feat-a.localhost")).isEqualTo("feat-a");
        assertThat(WorktreeHostPolicy.extractLocalhostSubdomainSlug("a.b.localhost")).isEqualTo("b");
        assertThat(WorktreeHostPolicy.extractLocalhostSubdomainSlug("localhost")).isNull();
        assertThat(WorktreeHostPolicy.extractLocalhostSubdomainSlug("example.com")).isNull();
    }

    @Test
    void matchesWildcardExtraHosts() {
        List<String> patterns = List.of("192.168.1.10", "*.dev.local");
        assertThat(WorktreeHostPolicy.matchesExtraAllowedHosts("192.168.1.10", patterns)).isTrue();
        assertThat(WorktreeHostPolicy.matchesExtraAllowedHosts("feat.dev.local", patterns)).isTrue();
        assertThat(WorktreeHostPolicy.matchesExtraAllowedHosts("dev.local", patterns)).isFalse();
        assertThat(WorktreeHostPolicy.matchesExtraAllowedHosts("prod.example.com", patterns)).isFalse();
    }

    @Test
    void allowsPureLoopbackAndDockerPrivateBridgeDirectConnections() {
        var policy = createPolicy(mockRoleService(), clientWithDisableThemePreview(false), null);
        var settings = WorktreePluginSettings.defaults();

        assertThat(policy.isAllowed(
            exchangeWithRemote("http://localhost:8090/", "localhost:8090", "127.0.0.1"), settings).block()).isTrue();
        assertThat(policy.isAllowed(
            exchangeWithRemote("http://feat-a.localhost:8090/", "feat-a.localhost:8090", "::1"), settings).block()).isTrue();
        // Docker Desktop / Linux bridge gateway IPs (direct, no public forwarding headers)
        assertThat(policy.isAllowed(
            exchangeWithRemote("http://feat-a.localhost:8090/", "feat-a.localhost:8090", "172.17.0.1"), settings).block()).isTrue();
        assertThat(policy.isAllowed(
            exchangeWithRemote("http://feat-a.localhost:8090/", "feat-a.localhost:8090", "192.168.65.1"), settings).block()).isTrue();
        assertThat(policy.isAllowed(
            exchangeWithRemote("http://feat-a.localhost:8090/", "feat-a.localhost:8090", "fd00::1"), settings).block()).isTrue();
        assertThat(policy.isAllowed(
            exchangeWithRemote("http://feat-a.localhost:8090/", "feat-a.localhost:8090", "fe80::1"), settings).block()).isTrue();
    }

    @Test
    void rejectsPublicRemoteForgedHostMissingRemoteAndForwardedPublicClients() {
        var policy = createPolicy(mockRoleService(), clientWithDisableThemePreview(false), null);
        var settings = WorktreePluginSettings.defaults();

        // Public IP forging localhost
        assertThat(policy.isAllowed(
            exchangeWithRemote("http://localhost:8090/", "localhost:8090", "203.0.113.10"), settings).block()).isFalse();
        assertThat(policy.isAllowed(
            exchangeWithRemote("http://feat-a.localhost:8090/", "feat-a.localhost:8090", "203.0.113.10"), settings).block()).isFalse();

        // Missing remoteAddress fails closed
        var noRemote = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://localhost:8090/").header("Host", "localhost:8090")
        );
        assertThat(policy.isAllowed(noRemote, settings).block()).isFalse();

        // Private reverse proxy forwarding public X-Forwarded-For (single and multi-hop)
        var xffSingle = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://feat-a.localhost:8090/")
                .header("Host", "feat-a.localhost:8090")
                .header("X-Forwarded-For", "203.0.113.10")
                .remoteAddress(new InetSocketAddress("172.17.0.1", 54321))
        );
        assertThat(policy.isAllowed(xffSingle, settings).block()).isFalse();

        var xffMultiHop = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://feat-a.localhost:8090/")
                .header("Host", "feat-a.localhost:8090")
                .header("X-Forwarded-For", "203.0.113.10, 172.17.0.1")
                .remoteAddress(new InetSocketAddress("172.17.0.1", 54321))
        );
        assertThat(policy.isAllowed(xffMultiHop, settings).block()).isFalse();

        // RFC 7239 Forwarded headers with public IPv4, IPv6, or unparseable unknown
        for (String forwarded : List.of(
            "for=203.0.113.10",
            "for=\"[2001:db8::1]:8080\";proto=https",
            "for=172.17.0.1, for=203.0.113.10",
            "for=unknown"
        )) {
            var ex = MockServerWebExchange.from(
                MockServerHttpRequest.get("http://feat-a.localhost:8090/")
                    .header("Host", "feat-a.localhost:8090")
                    .header("Forwarded", forwarded)
                    .remoteAddress(new InetSocketAddress("172.17.0.1", 54321))
            );
            assertThat(policy.isAllowed(ex, settings).block())
                .as("Forwarded=%s must be rejected", forwarded)
                .isFalse();
        }

        // Private forwarding chain stays allowed
        var privateChain = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://feat-a.localhost:8090/")
                .header("Host", "feat-a.localhost:8090")
                .header("X-Forwarded-For", "127.0.0.1, 172.17.0.1")
                .header("Forwarded", "for=172.17.0.1;proto=http")
                .remoteAddress(new InetSocketAddress("172.17.0.1", 54321))
        );
        assertThat(policy.isAllowed(privateChain, settings).block()).isTrue();

        // X-Forwarded-Host must never override real Host header
        var spoofedForwardedHost = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://blog.example.com/")
                .header("Host", "blog.example.com")
                .header("X-Forwarded-Host", "localhost")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
        );
        assertThat(policy.isAllowed(spoofedForwardedHost, settings).block()).isFalse();
    }

    @Test
    void respectsSystemDisableThemePreviewAndFailsClosedOnSystemConfigError() {
        var roleService = mockRoleService();
        var policy = createPolicy(roleService, clientWithDisableThemePreview(true), null);
        var settings = WorktreePluginSettings.defaults();

        // Anonymous loopback user cannot bypass disableThemePreview=true
        var anonLocal = exchangeWithRemote("http://feat-a.localhost:8090/", "feat-a.localhost:8090", "127.0.0.1");
        assertThat(policy.isAllowed(anonLocal, settings).block()).isFalse();

        // Plugin-manage-only user cannot bypass Halo's disableThemePreview
        var pluginMgrLocal = exchangeWithRemote("http://feat-a.localhost:8090/", "feat-a.localhost:8090", "127.0.0.1");
        assertThat(policy.isAllowed(pluginMgrLocal, settings)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authForSubject("plugin-manager")))
            .block()).isFalse();

        // Theme manager and super-role may still preview when disableThemePreview=true
        var themeMgrLocal = exchangeWithRemote("http://feat-a.localhost:8090/", "feat-a.localhost:8090", "127.0.0.1");
        assertThat(policy.isAllowed(themeMgrLocal, settings)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authForSubject("theme-manager")))
            .block()).isTrue();

        var superLocal = exchangeWithRemote("http://feat-a.localhost:8090/", "feat-a.localhost:8090", "127.0.0.1");
        assertThat(policy.isAllowed(superLocal, settings)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authForSubject("super")))
            .block()).isTrue();

        // System config read failure fails closed
        var errorClient = mock(ReactiveExtensionClient.class);
        when(errorClient.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG))
            .thenReturn(Mono.error(new RuntimeException("db unavailable")));
        var failClosedPolicy = createPolicy(roleService, errorClient, null);
        assertThat(failClosedPolicy.isAllowed(
            exchangeWithRemote("http://feat-a.localhost:8090/", "feat-a.localhost:8090", "127.0.0.1"),
            settings
        ).block()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
        "super, true, true",
        "super, false, false",
        "plugin-manager, true, true",
        "plugin-manager, false, false",
        "theme-manager, true, true",
        "theme-manager, false, false",
        "regular, true, false",
        "regular, false, false",
        "anonymous, true, false",
        "anonymous, false, false"
    })
    void remoteAdminPreviewMatrixRespectsOrSemanticsAndSwitch(
        String subject,
        boolean allowRemoteAdminPreview,
        boolean expectedAllowed
    ) {
        var roleService = mockRoleService();
        var repo = new WebSessionServerSecurityContextRepository();
        var policy = createPolicy(roleService, clientWithDisableThemePreview(false), repo);

        var settings = WorktreePluginSettings.defaults();
        settings.getSecurity().setAllowRemoteAdminPreview(allowRemoteAdminPreview);

        // Simulate Halo runtime: AdditionalWebFilter runs BEFORE Spring Security populates Reactor context,
        // so only WebSession carries SPRING_SECURITY_CONTEXT.
        var exchange = exchangeWithRemote("http://blog.example.com/", "blog.example.com", "203.0.113.20");
        if (!"anonymous".equals(subject)) {
            SecurityContext ctx = new SecurityContextImpl(authForSubject(subject));
            exchange.getSession().block().getAttributes()
                .put(WebSessionServerSecurityContextRepository.DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME, ctx);
        }

        AtomicBoolean result = new AtomicBoolean(false);
        WebFilter filter = (ex, chain) -> policy.isAllowed(ex, settings)
            .doOnNext(result::set)
            .then(chain.filter(ex));

        filter.filter(exchange, ex -> Mono.empty()).block();
        assertThat(result.get())
            .as("subject=%s allowRemoteAdminPreview=%s", subject, allowRemoteAdminPreview)
            .isEqualTo(expectedAllowed);

        // Ensure legacy UI permission string is never passed to RoleService.contains
        verify(roleService, never()).contains(anyCollection(), eq(Set.of("plugin:theme-worktree:manage")));
    }

    @Test
    void supportsSpringSecurityReactiveContextWhenPopulatedByFilterChain() {
        var roleService = mockRoleService();
        ServerSecurityContextRepository emptyRepo = mock(ServerSecurityContextRepository.class);
        when(emptyRepo.load(org.mockito.ArgumentMatchers.any(ServerWebExchange.class))).thenReturn(Mono.empty());
        var policy = createPolicy(roleService, clientWithDisableThemePreview(false), emptyRepo);

        var settings = WorktreePluginSettings.defaults();
        settings.getSecurity().setAllowRemoteAdminPreview(true);

        var exchange = exchangeWithRemote("http://blog.example.com/", "blog.example.com", "203.0.113.20");
        assertThat(policy.isAllowed(exchange, settings)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authForSubject("plugin-manager")))
            .block()).isTrue();
        assertThat(policy.isAllowed(exchange, settings)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authForSubject("regular")))
            .block()).isFalse();
    }
}
