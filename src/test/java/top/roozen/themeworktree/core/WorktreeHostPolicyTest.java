package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import run.halo.app.core.user.service.RoleService;
import top.roozen.themeworktree.config.WorktreePluginSettings;

class WorktreeHostPolicyTest {

    private final WorktreeHostPolicy policy = new WorktreeHostPolicy(mock(RoleService.class));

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
    void allowsLoopbackAndFailsClosedForRemoteByDefault() {
        var settings = WorktreePluginSettings.defaults();
        var local = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://feat-a.localhost:8090/").header("Host", "feat-a.localhost:8090")
        );
        var remote = MockServerWebExchange.from(
            MockServerHttpRequest.get("http://blog.example.com/").header("Host", "blog.example.com")
        );

        assertThat(policy.isAllowed(local, settings).block()).isTrue();
        assertThat(policy.isAllowed(remote, settings).block()).isFalse();
    }
}
