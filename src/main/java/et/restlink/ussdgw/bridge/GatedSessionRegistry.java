package et.restlink.ussdgw.bridge;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;

import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * In-memory hints for AS / {@link et.restlink.ussdgw.service.AsPullRouter} after a gate.
 * Keyed by correlation id; secondary index by MSISDN+shortCode and JSESSIONID for re-push.
 * Not durable across restart — same class of state as NI park.
 */
@ApplicationScoped
public class GatedSessionRegistry {
    private static final Logger LOG = LogManager.getLogger(GatedSessionRegistry.class);

    /** Default retention for a gated hint (classic bridgeStateTtlSec-ish). */
    public static final long DEFAULT_TTL_MS = 180_000L;
    /**
     * Default bound: hints are best-effort, never an unbounded leak (P1-9). A production host
     * raises it ({@code ussd.bridge.gated-max-entries}): with a stalled AS every session is gated,
     * 5k TPS x the 180 s TTL is ~900k hints.
     */
    public static final int MAX_ENTRIES = 10_000;

    private final ConcurrentHashMap<String, GatedSessionMeta> byCorr = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> msisdnScToCorr = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> jsessionToCorr = new ConcurrentHashMap<>();
    /** Stamp order, oldest first: at the cap the head goes, in O(1). May hold already-gone ids. */
    private final ConcurrentLinkedQueue<String> order = new ConcurrentLinkedQueue<>();
    private final AtomicLong evicted = new AtomicLong();
    private volatile long ttlMs = DEFAULT_TTL_MS;
    private volatile int maxEntries = MAX_ENTRIES;
    private volatile long lastCapWarnMs;

    @ConfigProperty(name = "ussd.bridge.gated-max-entries", defaultValue = "10000")
    int configuredMaxEntries = MAX_ENTRIES;

    @PostConstruct
    void init() {
        setMaxEntries(configuredMaxEntries);
    }

    public void setTtlMs(long ttlMs) {
        this.ttlMs = Math.max(1_000L, ttlMs);
    }

    public void setMaxEntries(int maxEntries) {
        this.maxEntries = Math.max(100, maxEntries);
    }

    /** Current cap ({@code ussd.bridge.gated-max-entries}). */
    public int maxEntries() {
        return maxEntries;
    }

    /** Hints dropped at the cap since boot (status / metrics). */
    public long evictedCount() {
        return evicted.get();
    }

    public void stamp(GatedSessionMeta meta) {
        if (meta == null || meta.correlationId() == null || meta.correlationId().isBlank()) {
            return;
        }
        String corr = meta.correlationId().trim();
        // At the cap the oldest stamp goes, in O(1). It used to sweep and then scan the whole map
        // on EVERY stamp (plus a WARN line each): with a stalled AS that is every session.
        if (!byCorr.containsKey(corr)) {
            while (byCorr.size() >= maxEntries && evictOldest()) {
                // keep going until there is room
            }
        }
        GatedSessionMeta prior = byCorr.put(corr, meta);
        if (prior != null) {
            dropSecondary(prior);
        } else {
            order.add(corr);
        }
        indexSecondary(meta);
        LOG.debug("Gated session stamped corr={} reason={} jsession={} gateMs={} ewmaMs={}",
                corr, meta.gateReason(), meta.jsessionId(), meta.gateMs(), meta.observedEwmaMs());
    }

    public Optional<GatedSessionMeta> peek(String correlationId) {
        return getLive(correlationId);
    }

    /** Consume (remove) by correlation — one-shot for a later pull/push. */
    public Optional<GatedSessionMeta> take(String correlationId) {
        Optional<GatedSessionMeta> live = getLive(correlationId);
        if (live.isEmpty()) {
            return Optional.empty();
        }
        GatedSessionMeta m = live.get();
        byCorr.remove(m.correlationId(), m);
        dropSecondary(m);
        return Optional.of(m);
    }

    public Optional<GatedSessionMeta> peekByJsession(String jsessionId) {
        if (jsessionId == null || jsessionId.isBlank()) {
            return Optional.empty();
        }
        String corr = jsessionToCorr.get(jsessionId.trim());
        return corr == null ? Optional.empty() : getLive(corr);
    }

    public Optional<GatedSessionMeta> peekByMsisdnShortCode(String msisdn, String shortCode) {
        String key = msisdnScKey(msisdn, shortCode);
        if (key == null) {
            return Optional.empty();
        }
        String corr = msisdnScToCorr.get(key);
        return corr == null ? Optional.empty() : getLive(corr);
    }

    /**
     * Prefer correlation hint; else MSISDN+shortCode. Does not consume — pull may
     * still need the hint if AS retries.
     */
    public Optional<GatedSessionMeta> resolveForPull(String correlationId, String msisdn,
                                                     String shortCode) {
        Optional<GatedSessionMeta> byId = getLive(correlationId);
        if (byId.isPresent()) {
            return byId;
        }
        return peekByMsisdnShortCode(msisdn, shortCode);
    }

    public int size() {
        sweepExpired();
        return byCorr.size();
    }

    /**
     * Drop expired hints across all three maps. Runs periodically from
     * {@code BridgeGateScheduler.reclaimExpiredTx} (P1-9) — {@link #size()} alone
     * has no production caller.
     */
    public void sweepExpired() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, GatedSessionMeta>> it = byCorr.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, GatedSessionMeta> e = it.next();
            GatedSessionMeta m = e.getValue();
            if (m.stampedAtMs() > 0 && (now - m.stampedAtMs()) > ttlMs) {
                it.remove();
                dropSecondary(m);
            }
        }
        // Forget ids that left the map (taken, swept) so the order queue stays bounded.
        order.removeIf(c -> !byCorr.containsKey(c));
    }

    /**
     * Drop the oldest live stamp. Ids already taken or swept are skipped on the way.
     *
     * @return false when nothing is left to drop
     */
    private boolean evictOldest() {
        String head;
        while ((head = order.poll()) != null) {
            GatedSessionMeta m = byCorr.remove(head);
            if (m != null) {
                dropSecondary(m);
                evicted.incrementAndGet();
                long now = System.currentTimeMillis();
                if (now - lastCapWarnMs > 10_000L) {
                    lastCapWarnMs = now;
                    LOG.warn("GatedSessionRegistry at cap {} — evicting oldest hints ({} so far)",
                            maxEntries, evicted.get());
                }
                return true;
            }
        }
        return false;
    }

    public void clear() {
        order.clear();
        byCorr.clear();
        msisdnScToCorr.clear();
        jsessionToCorr.clear();
    }

    private Optional<GatedSessionMeta> getLive(String correlationId) {
        if (correlationId == null || correlationId.isBlank()) {
            return Optional.empty();
        }
        String corr = correlationId.trim();
        GatedSessionMeta m = byCorr.get(corr);
        if (m == null) {
            return Optional.empty();
        }
        if (expired(m)) {
            byCorr.remove(corr, m);
            dropSecondary(m);
            return Optional.empty();
        }
        return Optional.of(m);
    }

    private boolean expired(GatedSessionMeta m) {
        return m.stampedAtMs() > 0
                && (System.currentTimeMillis() - m.stampedAtMs()) > ttlMs;
    }

    private void indexSecondary(GatedSessionMeta meta) {
        String msisdnKey = msisdnScKey(meta.msisdn(), meta.shortCode());
        if (msisdnKey != null) {
            msisdnScToCorr.put(msisdnKey, meta.correlationId());
        }
        if (meta.jsessionId() != null && !meta.jsessionId().isBlank()) {
            jsessionToCorr.put(meta.jsessionId().trim(), meta.correlationId());
        }
    }

    private void dropSecondary(GatedSessionMeta meta) {
        if (meta == null) {
            return;
        }
        String msisdnKey = msisdnScKey(meta.msisdn(), meta.shortCode());
        if (msisdnKey != null) {
            msisdnScToCorr.remove(msisdnKey, meta.correlationId());
        }
        if (meta.jsessionId() != null && !meta.jsessionId().isBlank()) {
            jsessionToCorr.remove(meta.jsessionId().trim(), meta.correlationId());
        }
    }

    static String msisdnScKey(String msisdn, String shortCode) {
        if (msisdn == null || msisdn.isBlank() || shortCode == null || shortCode.isBlank()) {
            return null;
        }
        return msisdn.trim() + '|' + shortCode.trim();
    }
}
