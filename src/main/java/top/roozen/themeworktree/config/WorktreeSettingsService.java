package top.roozen.themeworktree.config;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.plugin.ReactiveSettingFetcher;

@Component
@RequiredArgsConstructor
public class WorktreeSettingsService {

    private static final long CACHE_TTL_NANOS = Duration.ofSeconds(2).toNanos();

    private final ReactiveSettingFetcher settingFetcher;
    private final AtomicReference<WorktreePluginSettings> cachedSettings = new AtomicReference<>();
    private volatile long expiresAtNanos = 0L;

    public Mono<WorktreePluginSettings> getSettings() {
        long now = System.nanoTime();
        WorktreePluginSettings cached = cachedSettings.get();
        if (cached != null && now < expiresAtNanos) {
            return Mono.just(cached);
        }

        var basicMono = settingFetcher.fetch("basic", WorktreePluginSettings.Basic.class)
            .defaultIfEmpty(new WorktreePluginSettings.Basic());
        var routingMono = settingFetcher.fetch("routing", WorktreePluginSettings.Routing.class)
            .defaultIfEmpty(new WorktreePluginSettings.Routing());
        var securityMono = settingFetcher.fetch("security", WorktreePluginSettings.Security.class)
            .defaultIfEmpty(new WorktreePluginSettings.Security());

        return Mono.zip(basicMono, routingMono, securityMono)
            .map(tuple -> {
                var settings = new WorktreePluginSettings();
                settings.setBasic(tuple.getT1());
                settings.setRouting(tuple.getT2());
                settings.setSecurity(tuple.getT3());
                return settings;
            })
            .doOnNext(settings -> {
                cachedSettings.set(settings);
                expiresAtNanos = System.nanoTime() + CACHE_TTL_NANOS;
            })
            .onErrorReturn(cached != null ? cached : WorktreePluginSettings.defaults());
    }

    public void invalidate() {
        expiresAtNanos = 0L;
        cachedSettings.set(null);
    }
}
