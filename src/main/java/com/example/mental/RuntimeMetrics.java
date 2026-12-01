package com.example.mental;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

@Component
final class RuntimeMetrics {
    private final MeterRegistry registry;
    private final Timer firstEvent;
    private final AtomicLong alertBacklog = new AtomicLong(-1);

    RuntimeMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.firstEvent = registry.timer("mental.chat.first.event");
        registry.gauge("mental.alert.backlog", alertBacklog);
    }

    void firstEvent(long started) {
        firstEvent.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
    }

    void failure(String code) {
        registry.counter("mental.api.failures", "code", code).increment();
    }

    void alertBacklog(long count) { alertBacklog.set(count); }
}
