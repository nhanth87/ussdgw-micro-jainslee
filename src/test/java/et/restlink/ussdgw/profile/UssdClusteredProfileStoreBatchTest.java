package et.restlink.ussdgw.profile;

import com.microjainslee.api.ProfileID;
import com.microjainslee.api.ProfileMutation;
import com.microjainslee.cluster.ClusterManager;
import com.microjainslee.core.MicroSleeConfiguration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What one flush cycle of the Profile facility costs in {@link UssdClusteredProfileStore}:
 * the rows of a cycle are written together, and a row that was never written is not removed.
 */
class UssdClusteredProfileStoreBatchTest {

    @TempDir
    Path tempDir;

    private ClusterManager manager;
    private UssdClusteredProfileStore store;

    @BeforeEach
    void start() {
        manager = new ClusterManager(MicroSleeConfiguration.builder().build(), "ussd-batch-test");
        manager.start();
        store = new UssdClusteredProfileStore(manager, tempDir.resolve("profiles"), true);
    }

    @AfterEach
    void stop() {
        store.close();
        manager.stop();
    }

    @Test
    void rowsOfOneCycleAreWrittenToBothTables() {
        store.storeBatch(List.of(
                ProfileMutation.upsert(tx("corr-1"), Map.of("msisdn", "251911000001", "generation", 1)),
                ProfileMutation.upsert(tx("corr-2"), Map.of("msisdn", "251911000002", "generation", 0)),
                ProfileMutation.upsert(user("251911000001"), Map.of("lastShortCode", "*804#"))));

        assertThat(store.loadFields(tx("corr-1"))).containsEntry("generation", 1);
        assertThat(store.loadFields(tx("corr-2"))).containsEntry("msisdn", "251911000002");
        assertThat(store.loadFields(user("251911000001"))).containsEntry("lastShortCode", "*804#");
        assertThat(store.status())
                .containsEntry("cluster.profile.batches", 1L)
                .containsEntry("cluster.profile.rowsWritten", 3L)
                .containsEntry("cluster.profile.rowsRemoved", 0L)
                .containsEntry("cluster.profile.rowsNeverWritten", 0L);
    }

    @Test
    void rowCreatedAndRemovedInsideOneCycleCostsNothing() {
        // The facility reports only the final state of a dirty row: a session that began and
        // ended between two flushes arrives as a single DELETE of a row this store never saw.
        store.storeBatch(List.of(ProfileMutation.delete(tx("short-lived"))));

        assertThat(store.listProfileNames(UssdTxProfile.TABLE_NAME)).isEmpty();
        assertThat(store.status())
                .containsEntry("cluster.profile.rowsRemoved", 0L)
                .containsEntry("cluster.profile.rowsNeverWritten", 1L);
    }

    @Test
    void writtenRowIsRemovedFromCacheAndDisk() {
        store.storeBatch(List.of(ProfileMutation.upsert(tx("corr-9"), Map.of("generation", 2))));
        store.storeBatch(List.of(ProfileMutation.delete(tx("corr-9"))));

        assertThat(store.listProfileNames(UssdTxProfile.TABLE_NAME)).doesNotContain("corr-9");
        assertThat(store.loadTable(UssdTxProfile.TABLE_NAME)).doesNotContainKey("corr-9");
        assertThat(store.status())
                .containsEntry("cluster.profile.rowsWritten", 1L)
                .containsEntry("cluster.profile.rowsRemoved", 1L);
    }

    @Test
    void newestStateOfARowReplacesTheOlderOne() {
        store.storeBatch(List.of(ProfileMutation.upsert(tx("corr-5"), Map.of("generation", 1))));
        store.storeBatch(List.of(ProfileMutation.upsert(tx("corr-5"), Map.of("generation", 2))));

        assertThat(store.loadFields(tx("corr-5"))).containsEntry("generation", 2);
    }

    @Test
    void rowsSurviveARestartThroughTheProfileDir() {
        store.storeBatch(List.of(ProfileMutation.upsert(tx("corr-7"), Map.of("generation", 3))));
        store.close();
        manager.stop();

        manager = new ClusterManager(MicroSleeConfiguration.builder().build(), "ussd-batch-test");
        manager.start();
        store = new UssdClusteredProfileStore(manager, tempDir.resolve("profiles"), true);

        assertThat(store.loadFields(tx("corr-7"))).containsEntry("generation", 3);
    }

    private static ProfileID tx(String correlationId) {
        return new ProfileID(UssdTxProfile.TABLE_NAME, correlationId);
    }

    private static ProfileID user(String msisdn) {
        return new ProfileID(UssdUserProfile.TABLE_NAME, msisdn);
    }
}
