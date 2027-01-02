package top.roozen.themeworktree.endpoint;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.core.ThemeContextBridge;
import top.roozen.themeworktree.core.WorktreeConflictException;
import top.roozen.themeworktree.core.WorktreeManagerService;
import top.roozen.themeworktree.core.WorktreeOverlayManager;

class WorktreeConsoleEndpointTest {

    @Test
    void mapsConflictAndValidationErrorsOnRegisterAndUpdate() {
        var manager = mock(WorktreeManagerService.class);
        var overlay = mock(WorktreeOverlayManager.class);
        var bridge = mock(ThemeContextBridge.class);
        var settings = mock(WorktreeSettingsService.class);

        var endpoint = new WorktreeConsoleEndpoint(manager, overlay, bridge, settings);
        var client = WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();

        // Duplicate worktreePath -> 409 Conflict with existing slug in message
        when(manager.registerManual(any()))
            .thenReturn(Mono.error(new WorktreeConflictException("该目录已登记为 feat-a，请勿重复登记")));

        client.post()
            .uri("/worktrees")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"worktreePath\":\"/root/worktrees/feat-a\"}")
            .exchange()
            .expectStatus().isEqualTo(HttpStatus.CONFLICT)
            .expectBody()
            .jsonPath("$.message").value(msg ->
                org.assertj.core.api.Assertions.assertThat(msg.toString()).contains("feat-a"));

        // Validation error -> 400 Bad Request
        when(manager.registerManual(any()))
            .thenReturn(Mono.error(new IllegalArgumentException("worktreePath 不能为空")));

        client.post()
            .uri("/worktrees")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{}")
            .exchange()
            .expectStatus().isBadRequest()
            .expectBody()
            .jsonPath("$.message").isEqualTo("worktreePath 不能为空");

        // Slug conflict on update -> 409 Conflict
        when(manager.update(eq("wt-demo-b"), any()))
            .thenReturn(Mono.error(new WorktreeConflictException("slug 已被占用: feat-a")));

        client.put()
            .uri("/worktrees/wt-demo-b")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"slug\":\"feat-a\"}")
            .exchange()
            .expectStatus().isEqualTo(HttpStatus.CONFLICT)
            .expectBody()
            .jsonPath("$.message").isEqualTo("slug 已被占用: feat-a");

        // sync-config: UPDATED/UNCHANGED -> 200, ISOLATED -> 400, mirror FAILED -> 422
        when(manager.syncConfigDetailed("wt-demo-a"))
            .thenReturn(Mono.just(new WorktreeManagerService.SyncConfigResult(
                "UNCHANGED", false, "配置与主主题一致（无需更新）", null)));
        client.post()
            .uri("/worktrees/wt-demo-a/sync-config")
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.status").isEqualTo("UNCHANGED")
            .jsonPath("$.updated").isEqualTo(false);

        when(manager.syncConfigDetailed("wt-demo-iso"))
            .thenReturn(Mono.error(new IllegalArgumentException("当前处于 ISOLATED（独立配置）模式")));
        client.post()
            .uri("/worktrees/wt-demo-iso/sync-config")
            .exchange()
            .expectStatus().isBadRequest()
            .expectBody()
            .jsonPath("$.message").value(msg ->
                org.assertj.core.api.Assertions.assertThat(msg.toString()).contains("ISOLATED"));

        when(manager.syncConfigDetailed("wt-demo-fail"))
            .thenReturn(Mono.error(new IllegalStateException("镜像 ConfigMap 失败")));
        client.post()
            .uri("/worktrees/wt-demo-fail/sync-config")
            .exchange()
            .expectStatus().isEqualTo(HttpStatus.valueOf(422))
            .expectBody()
            .jsonPath("$.message").isEqualTo("镜像 ConfigMap 失败");
    }
}
