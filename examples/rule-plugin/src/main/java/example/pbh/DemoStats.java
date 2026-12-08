package example.pbh;

import java.util.concurrent.atomic.AtomicLong;

public final class DemoStats {
    private final AtomicLong matches = new AtomicLong();

    public void recordMatch() {
        matches.incrementAndGet();
    }

    public long matches() {
        return matches.get();
    }
}
