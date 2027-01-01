package top.roozen.themeworktree;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.core.WorktreeManagerService;
import top.roozen.themeworktree.core.WorktreeOverlayManager;
import top.roozen.themeworktree.core.WorktreeRegistry;

@Slf4j
@Component
@RequiredArgsConstructor
public class WorktreeStartupLifecycle {

    private final WorktreeSettingsService settingsService;
    private final WorktreeManagerService managerService;
    private final WorktreeOverlayManager overlayManager;
    private final WorktreeRegistry registry;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Disposable startTask;
    private volatile Disposable scanTimer;

    public void onPluginStarted() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        startTask = Mono.delay(Duration.ofSeconds(1))
            .flatMap(ignored -> settingsService.getSettings())
            .flatMap(settings -> {
                Mono<Void> init = managerService.refreshRegistryAndRestoreShadows();
                if (settings.getBasic().isEnabled() && settings.getBasic().isAutoScanOnStart()) {
                    init = init.then(managerService.scanAllRoots().then());
                }
                int interval = settings.getBasic().effectiveIntervalSeconds();
                if (settings.getBasic().isEnabled() && interval >= 5) {
                    schedulePeriodicScan(interval);
                }
                return init;
            })
            .doOnSuccess(ignored -> log.info("Theme Worktree startup initialization completed."))
            .doOnError(e -> log.warn("Theme Worktree startup initialization warning: {}", e.getMessage()))
            .onErrorComplete()
            .subscribe();
    }

    private void schedulePeriodicScan(int intervalSeconds) {
        if (scanTimer != null) {
            scanTimer.dispose();
        }
        scanTimer = Flux.interval(Duration.ofSeconds(intervalSeconds))
            .flatMap(tick -> managerService.scanAllRoots()
                .onErrorResume(e -> {
                    log.debug("Periodic worktree scan skipped: {}", e.getMessage());
                    return Mono.empty();
                }))
            .subscribe();
    }

    public void onPluginStopped() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (startTask != null) {
            startTask.dispose();
            startTask = null;
        }
        if (scanTimer != null) {
            scanTimer.dispose();
            scanTimer = null;
        }
        registry.clear();
        try {
            overlayManager.cleanupAllManagedShadows().block(Duration.ofSeconds(10));
        } catch (Exception e) {
            log.warn("Failed cleaning up shadow themes on stop: {}", e.getMessage());
        }
    }
}
