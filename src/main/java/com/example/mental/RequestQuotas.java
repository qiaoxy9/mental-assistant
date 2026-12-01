package com.example.mental;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("production")
final class RequestQuotas {
    private final int globalRate;
    private final int loginRate;
    private final int chatRate;
    private final int accountStreams;
    private final int globalStreams;
    private final Map<String, Integer> requests = new HashMap<>();
    private final Map<String, Integer> streams = new HashMap<>();
    private long windowStarted = System.nanoTime();
    private int activeStreams;

    RequestQuotas(@Value("${app.rate.global:600}") int globalRate,
                  @Value("${app.rate.login:8}") int loginRate,
                  @Value("${app.rate.chat:30}") int chatRate,
                  @Value("${app.rate.account-streams:2}") int accountStreams,
                  @Value("${app.rate.global-streams:32}") int globalStreams) {
        this.globalRate = positive(globalRate);
        this.loginRate = positive(loginRate);
        this.chatRate = positive(chatRate);
        this.accountStreams = positive(accountStreams);
        this.globalStreams = positive(globalStreams);
    }

    boolean api() { return take("global", globalRate); }
    boolean loginIngress() { return take("login", globalRate / 10 + 1); }
    boolean loginAccount(String username) { return take("login:" + username, loginRate); }
    boolean conversation(String account) { return take("chat:" + account, chatRate); }

    private synchronized boolean take(String key, int limit) {
        long now = System.nanoTime();
        if (now - windowStarted >= TimeUnit.MINUTES.toNanos(1)) {
            requests.clear();
            windowStarted = now;
        }
        Integer count = requests.get(key);
        if ((count != null && count >= limit) || (count == null && requests.size() >= 10_000)) return false;
        requests.put(key, count == null ? 1 : count + 1);
        return true;
    }

    synchronized boolean acquireStream(String account) {
        int count = streams.getOrDefault(account, 0);
        if (activeStreams >= globalStreams || count >= accountStreams) return false;
        activeStreams++;
        streams.put(account, count + 1);
        return true;
    }

    synchronized void releaseStream(String account) {
        activeStreams--;
        streams.computeIfPresent(account, (key, count) -> count == 1 ? null : count - 1);
    }

    private static int positive(int value) {
        if (value < 1) throw new IllegalArgumentException("Production limits must be positive");
        return value;
    }
}
