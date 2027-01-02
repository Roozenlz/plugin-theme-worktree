package top.roozen.themeworktree.endpoint;

import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.core.ThemeContextBridge;
import top.roozen.themeworktree.core.WorktreeConflictException;
import top.roozen.themeworktree.core.WorktreeManagerService;
import top.roozen.themeworktree.core.WorktreeOverlayManager;

@Component
@RequiredArgsConstructor
public class WorktreeConsoleEndpoint implements CustomEndpoint {

    private final WorktreeManagerService managerService;
    private final WorktreeOverlayManager overlayManager;
    private final ThemeContextBridge themeContextBridge;
    private final WorktreeSettingsService settingsService;

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("console.api.worktree.roozen.top/v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            .GET("/worktrees", this::listWorktrees, builder -> builder
                .operationId("ListThemeWorktrees")
                .description("List all registered theme worktrees and runtime capabilities."))
            .GET("/worktrees/browse", this::browseDirectories, builder -> builder
                .operationId("BrowseThemeWorktreeDirectories")
                .description("Browse allowed scan root subdirectories for manual registration."))
            .POST("/worktrees/scan", this::scanWorktrees, builder -> builder
                .operationId("ScanThemeWorktrees")
                .description("Scan configured container roots and reconcile auto-discovered worktrees."))
            .POST("/worktrees", this::registerWorktree, builder -> builder
                .operationId("RegisterThemeWorktree")
                .description("Manually register a worktree directory."))
            .PUT("/worktrees/{name}", this::updateWorktree, builder -> builder
                .operationId("UpdateThemeWorktree")
                .description("Update a registered worktree configuration."))
            .DELETE("/worktrees/{name}", this::deleteWorktree, builder -> builder
                .operationId("DeleteThemeWorktree")
                .description("Delete a worktree record and its shadow overlay theme."))
            .POST("/worktrees/{name}/reload", this::reloadWorktree, builder -> builder
                .operationId("ReloadThemeWorktree")
                .description("Rebuild overlay symlinks/manifests and request Halo theme reload."))
            .POST("/worktrees/{name}/sync-config", this::syncConfig, builder -> builder
                .operationId("SyncThemeWorktreeConfig")
                .description("Mirror base theme ConfigMap to the worktree shadow ConfigMap."))
            .POST("/worktrees/cleanup", this::cleanupMissing, builder -> builder
                .operationId("CleanupMissingThemeWorktrees")
                .description("Remove worktree records whose directories no longer exist."))
            .POST("/worktrees/sync-config-all", this::syncConfigAll, builder -> builder
                .operationId("SyncAllThemeWorktreeConfigs")
                .description("Mirror base theme ConfigMaps to all enabled READY worktrees."))
            .POST("/worktrees/reload-all", this::reloadAll, builder -> builder
                .operationId("ReloadAllThemeWorktrees")
                .description("Rebuild overlays and request Halo reload for all enabled worktrees."))
            .build();
    }

    private Mono<ServerResponse> listWorktrees(ServerRequest request) {
        return Mono.zip(
            managerService.listAll(),
            managerService.listBaseThemeNames(),
            settingsService.getSettings()
        ).flatMap(tuple -> {
            var settings = tuple.getT3();
            var routing = new LinkedHashMap<String, Object>();
            routing.put("subdomain", settings.getRouting().isSubdomainEnabled());
            routing.put("cookie", settings.getRouting().isCookieEnabled());
            routing.put("header", settings.getRouting().isHeaderEnabled());
            routing.put("uiPlugin", settings.getRouting().isUiPluginRoutingEnabled());
            routing.put("widget", settings.getRouting().isFrontendWidgetEnabled());
            routing.put("cleanUrlReflection", settings.getRouting().isCleanUrlReflectionEnabled());

            var body = new LinkedHashMap<String, Object>();
            body.put("items", tuple.getT1());
            body.put("baseThemes", tuple.getT2());
            body.put("themesRoot", overlayManager.getThemesRoot().toString());
            body.put("cleanUrlAvailable", themeContextBridge.isAvailable());
            body.put("pluginEnabled", settings.getBasic().isEnabled());
            body.put("scanRoots", settings.getBasic().effectiveScanRoots());
            body.put("routing", routing);
            body.put("scanning", managerService.isScanning());
            return ServerResponse.ok().bodyValue(body);
        });
    }

    private Mono<ServerResponse> browseDirectories(ServerRequest request) {
        String requestedPath = request.queryParam("path").orElse(null);
        return managerService.browseDirectories(requestedPath)
            .flatMap(result -> ServerResponse.ok().bodyValue(result))
            .onErrorResume(IllegalArgumentException.class, e ->
                ServerResponse.badRequest().bodyValue(Map.of("message", e.getMessage())));
    }

    private Mono<ServerResponse> scanWorktrees(ServerRequest request) {
        return managerService.scanAllRoots()
            .flatMap(result -> ServerResponse.ok().bodyValue(result))
            .onErrorResume(IllegalStateException.class, e ->
                ServerResponse.status(HttpStatus.CONFLICT).bodyValue(Map.of("message", e.getMessage())));
    }

    private Mono<ServerResponse> registerWorktree(ServerRequest request) {
        return request.bodyToMono(WorktreeManagerService.RegisterRequest.class)
            .flatMap(managerService::registerManual)
            .flatMap(saved -> ServerResponse.ok().bodyValue(saved))
            .onErrorResume(WorktreeConflictException.class, e ->
                ServerResponse.status(HttpStatus.CONFLICT).bodyValue(Map.of("message", e.getMessage())))
            .onErrorResume(IllegalArgumentException.class, e ->
                ServerResponse.badRequest().bodyValue(Map.of("message", e.getMessage())));
    }

    private Mono<ServerResponse> updateWorktree(ServerRequest request) {
        String name = request.pathVariable("name");
        return request.bodyToMono(WorktreeManagerService.UpdateRequest.class)
            .flatMap(req -> managerService.update(name, req))
            .flatMap(saved -> ServerResponse.ok().bodyValue(saved))
            .switchIfEmpty(ServerResponse.notFound().build())
            .onErrorResume(WorktreeConflictException.class, e ->
                ServerResponse.status(HttpStatus.CONFLICT).bodyValue(Map.of("message", e.getMessage())))
            .onErrorResume(IllegalArgumentException.class, e ->
                ServerResponse.badRequest().bodyValue(Map.of("message", e.getMessage())));
    }

    private Mono<ServerResponse> deleteWorktree(ServerRequest request) {
        String name = request.pathVariable("name");
        return managerService.delete(name)
            .flatMap(deleted -> Boolean.TRUE.equals(deleted)
                ? ServerResponse.noContent().build()
                : ServerResponse.notFound().build());
    }

    private Mono<ServerResponse> reloadWorktree(ServerRequest request) {
        String name = request.pathVariable("name");
        return managerService.reload(name)
            .flatMap(saved -> ServerResponse.ok().bodyValue(saved))
            .switchIfEmpty(ServerResponse.notFound().build())
            .onErrorResume(IllegalStateException.class, e ->
                ServerResponse.badRequest().bodyValue(Map.of("message", e.getMessage())));
    }

    private Mono<ServerResponse> syncConfig(ServerRequest request) {
        String name = request.pathVariable("name");
        return managerService.syncConfigDetailed(name)
            .flatMap(result -> ServerResponse.ok().bodyValue(result))
            .switchIfEmpty(ServerResponse.notFound().build())
            .onErrorResume(IllegalArgumentException.class, e ->
                ServerResponse.badRequest().bodyValue(Map.of("message", e.getMessage())))
            .onErrorResume(IllegalStateException.class, e ->
                ServerResponse.status(HttpStatus.valueOf(422)).bodyValue(Map.of("message", e.getMessage())));
    }

    private Mono<ServerResponse> cleanupMissing(ServerRequest request) {
        return managerService.cleanupMissing()
            .flatMap(removed -> ServerResponse.ok().bodyValue(Map.of("removed", removed)));
    }

    private Mono<ServerResponse> syncConfigAll(ServerRequest request) {
        return managerService.syncConfigAll()
            .flatMap(result -> ServerResponse.ok().bodyValue(result));
    }

    private Mono<ServerResponse> reloadAll(ServerRequest request) {
        return managerService.reloadAll()
            .flatMap(result -> ServerResponse.ok().bodyValue(result));
    }
}
