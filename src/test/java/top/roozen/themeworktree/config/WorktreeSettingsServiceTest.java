package top.roozen.themeworktree.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.plugin.ReactiveSettingFetcher;

class WorktreeSettingsServiceTest {

    @Test
    void fiftyConcurrentExpiredReadsTriggerOnlyOneFetchBatch() throws Exception {
        var fetcher = mock(ReactiveSettingFetcher.class);
        AtomicInteger basicFetchCalls = new AtomicInteger(0);
        when(fetcher.fetch("basic", WorktreePluginSettings.Basic.class))
            .thenAnswer(inv -> {
                basicFetchCalls.incrementAndGet();
                var b = new WorktreePluginSettings.Basic();
                b.setEnabled(true);
                return Mono.delay(Duration.ofMillis(40)).thenReturn(b);
            });
        when(fetcher.fetch("routing", WorktreePluginSettings.Routing.class))
            .thenAnswer(inv -> Mono.just(new WorktreePluginSettings.Routing()));
        when(fetcher.fetch("security", WorktreePluginSettings.Security.class))
            .thenAnswer(inv -> Mono.just(new WorktreePluginSettings.Security()));

        var service = new WorktreeSettingsService(fetcher);
        int threads = 50;
        CountDownLatch start = new CountDownLatch(1);
        List<WorktreePluginSettings> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<WorktreePluginSettings>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await(2, TimeUnit.SECONDS);
                    return service.getSettings().block(Duration.ofSeconds(5));
                }));
            }
            start.countDown();
            for (Future<WorktreePluginSettings> f : futures) {
                results.add(f.get(5, TimeUnit.SECONDS));
            }
        }

        assertThat(basicFetchCalls.get()).isEqualTo(1);
        assertThat(results).hasSize(threads);
        assertThat(results).allMatch(s -> s != null && s.getBasic().isEnabled());
        // All 50 callers received the exact same cached snapshot instance
        assertThat(results).allMatch(s -> s == results.get(0));
    }

    @Test
    void fetchFailureDoesNotPoisonCacheAndNextCallRecovers() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        AtomicBoolean fail = new AtomicBoolean(true);
        AtomicInteger basicCalls = new AtomicInteger(0);
        when(fetcher.fetch("basic", WorktreePluginSettings.Basic.class))
            .thenAnswer(inv -> {
                basicCalls.incrementAndGet();
                if (fail.get()) {
                    return Mono.error(new RuntimeException("transient db failure"));
                }
                var b = new WorktreePluginSettings.Basic();
                b.setAutoScanIntervalSeconds(30);
                return Mono.just(b);
            });
        when(fetcher.fetch("routing", WorktreePluginSettings.Routing.class))
            .thenAnswer(inv -> Mono.just(new WorktreePluginSettings.Routing()));
        when(fetcher.fetch("security", WorktreePluginSettings.Security.class))
            .thenAnswer(inv -> Mono.just(new WorktreePluginSettings.Security()));

        var service = new WorktreeSettingsService(fetcher);

        // First call fails -> falls back to defaults without caching
        var first = service.getSettings().block();
        assertThat(first).isNotNull();
        assertThat(first.getBasic().getAutoScanIntervalSeconds()).isNotEqualTo(30);
        assertThat(basicCalls.get()).isEqualTo(1);

        // Second call recovers and populates cache
        fail.set(false);
        var second = service.getSettings().block();
        assertThat(second).isNotNull();
        assertThat(second.getBasic().getAutoScanIntervalSeconds()).isEqualTo(30);
        assertThat(basicCalls.get()).isEqualTo(2);

        // Third call hits cache
        var third = service.getSettings().block();
        assertThat(third).isSameAs(second);
        assertThat(basicCalls.get()).isEqualTo(2);
    }

    @Test
    void invalidatePreventsInFlightStaleFetchFromPoisoningCache() throws Exception {
        var fetcher = mock(ReactiveSettingFetcher.class);
        Sinks.One<WorktreePluginSettings.Basic> firstSink = Sinks.one();
        AtomicInteger calls = new AtomicInteger(0);

        when(fetcher.fetch("basic", WorktreePluginSettings.Basic.class))
            .thenAnswer(inv -> {
                int n = calls.incrementAndGet();
                if (n == 1) {
                    return firstSink.asMono();
                }
                var fresh = new WorktreePluginSettings.Basic();
                fresh.setAutoScanIntervalSeconds(60);
                return Mono.just(fresh);
            });
        when(fetcher.fetch("routing", WorktreePluginSettings.Routing.class))
            .thenAnswer(inv -> Mono.just(new WorktreePluginSettings.Routing()));
        when(fetcher.fetch("security", WorktreePluginSettings.Security.class))
            .thenAnswer(inv -> Mono.just(new WorktreePluginSettings.Security()));

        var service = new WorktreeSettingsService(fetcher);
        var staleMono = service.getSettings();
        assertThat(calls.get()).isEqualTo(1);

        // Invalidate while first fetch is still in flight
        service.invalidate();

        // Now complete the stale first fetch
        var stale = new WorktreePluginSettings.Basic();
        stale.setAutoScanIntervalSeconds(11);
        firstSink.tryEmitValue(stale);
        assertThat(staleMono.block(Duration.ofSeconds(2)).getBasic().getAutoScanIntervalSeconds()).isEqualTo(11);

        // Next call must NOT see stale 11; it must fetch fresh 60
        var afterInvalidate = service.getSettings().block(Duration.ofSeconds(2));
        assertThat(afterInvalidate).isNotNull();
        assertThat(afterInvalidate.getBasic().getAutoScanIntervalSeconds()).isEqualTo(60);
        assertThat(calls.get()).isEqualTo(2);
    }
}
