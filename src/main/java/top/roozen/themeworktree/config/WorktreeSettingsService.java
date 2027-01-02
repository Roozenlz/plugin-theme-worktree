package top.roozen.themeworktree.config;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.plugin.ReactiveSettingFetcher;

@Component
@RequiredArgsConstructor
public class WorktreeSettingsService {

    private static final long CACHE_TTL_NANOS = Duration.ofSeconds(2).toNanos();

    private record CachedEntry(WorktreePluginSettings value, long expiresAtNanos) {
    }

    private record InFlight(long generation, Mono<WorktreePluginSettings> mono) {
    }

    private final ReactiveSettingFetcher settingFetcher;
    private final AtomicReference<CachedEntry> cacheRef = new AtomicReference<>();
    private final AtomicReference<InFlight> inFlightRef = new AtomicReference<>();
    private final AtomicLong generation = new AtomicLong(0L);

    public Mono<WorktreePluginSettings> getSettings() {
        long now = System.nanoTime();
        CachedEntry cached = cacheRef.get();
        if (cached != null && now < cached.expiresAtNanos()) {
            return Mono.just(cached.value());
        }

        long currentGen = generation.get();
        InFlight existing = inFlightRef.get();
        if (existing != null && existing.generation() == currentGen) {
            return existing.mono();
        }

        Sinks.One<WorktreePluginSettings> sink = Sinks.one();
        InFlight mine = new InFlight(currentGen, sink.asMono());
        if (!inFlightRef.compareAndSet(existing, mine)) {
            InFlight winner = inFlightRef.get();
            if (winner != null && winner.generation() == generation.get()) {
                return winner.mono();
            }
            return Mono.defer(this::getSettings);
        }

        WorktreePluginSettings fallback = cached != null ? cached.value() : WorktreePluginSettings.defaults();
        try {
            fetchFreshSettings()
                .subscribe(
                    fresh -> {
                        if (generation.get() == currentGen) {
                            cacheRef.set(new CachedEntry(fresh, System.nanoTime() + CACHE_TTL_NANOS));
                        }
                        inFlightRef.compareAndSet(mine, null);
                        sink.tryEmitValue(fresh);
                    },
                    err -> {
                        // Never poison cache on failure; clear in-flight so subsequent calls can retry.
                        inFlightRef.compareAndSet(mine, null);
                        sink.tryEmitValue(fallback);
                    }
                );
        } catch (Throwable t) {
            inFlightRef.compareAndSet(mine, null);
            sink.tryEmitValue(fallback);
        }
        return mine.mono();
    }

    private Mono<WorktreePluginSettings> fetchFreshSettings() {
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
            });
    }

    public void invalidate() {
        generation.incrementAndGet();
        cacheRef.set(null);
        inFlightRef.set(null);
    }
}
