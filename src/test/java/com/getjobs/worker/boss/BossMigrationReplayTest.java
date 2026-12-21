package com.getjobs.worker.boss;

import com.getjobs.application.mapper.BlacklistMapper;
import com.getjobs.application.mapper.BossConfigMapper;
import com.getjobs.application.mapper.BossIndustryMapper;
import com.getjobs.application.mapper.BossJobDataMapper;
import com.getjobs.application.mapper.BossOptionMapper;
import com.getjobs.application.service.BossService;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Rehearse schema migration on a coherent copy; never modify the live database. */
@EnabledIfEnvironmentVariable(named = "BOSS_MIGRATION_REPLAY", matches = "1")
class BossMigrationReplayTest {
    @Test
    void rehearsesMigrationOnProductionDatabaseCopy() throws Exception {
        String configured = System.getenv("BOSS_MIGRATION_SOURCE");
        Path source = Path.of(configured == null || configured.isBlank()
                ? "build/reports/migration-rehearsal-src.db" : configured);
        Assumptions.assumeTrue(Files.isRegularFile(source));

        Path copy = Files.createTempFile("boss-migration-rehearsal-", ".db");
        try {
            Files.copy(source, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            SQLiteDataSource dataSource = new SQLiteDataSource();
            dataSource.setUrl("jdbc:sqlite:" + copy.toAbsolutePath().toString().replace('\\', '/'));

            Snapshot before = snapshot(dataSource.getConnection());
            assertFalse(before.columns.contains("ai_audit"));

            BossService service = new BossService(
                    mock(BossOptionMapper.class),
                    mock(BossIndustryMapper.class),
                    mock(BossConfigMapper.class),
                    mock(BlacklistMapper.class),
                    mock(BossJobDataMapper.class),
                    dataSource);
            service.ensureBossDataColumnOrder();

            Snapshot after = snapshot(dataSource.getConnection());
            assertTrue(after.columns.contains("ai_audit"));
            assertEquals(before.rowCount, after.rowCount);
            assertEquals(before.checksum, after.checksum);
            assertEquals("ok", after.integrity);

            String summary = "migration-replay rows=" + after.rowCount
                    + " checksum=" + after.checksum
                    + " integrity=" + after.integrity
                    + " ai_audit_added=" + !before.columns.contains("ai_audit")
                    + " ai_audit_present=" + after.columns.contains("ai_audit");
            System.out.println(summary);
            Path report = Path.of("build/reports/migration-replay.txt");
            Files.writeString(report, summary + "\n");
        } finally {
            Files.deleteIfExists(copy);
        }
    }

    private static Snapshot snapshot(Connection connection) throws Exception {
        Snapshot snapshot = new Snapshot();
        try (Connection conn = connection; Statement st = conn.createStatement()) {
            try (ResultSet rows = st.executeQuery("PRAGMA table_info('boss_data')")) {
                while (rows.next()) snapshot.columns.add(rows.getString("name"));
            }
            List<String> dataColumns = new ArrayList<>(snapshot.columns);
            dataColumns.remove("ai_audit");
            String select = "SELECT " + String.join(",", dataColumns)
                    + " FROM boss_data ORDER BY id";
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (ResultSet rows = st.executeQuery(select)) {
                while (rows.next()) {
                    snapshot.rowCount++;
                    for (int i = 1; i <= dataColumns.size(); i++) {
                        String value = rows.getString(i);
                        if (value == null) value = "";
                        digest.update(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        digest.update((byte) 0);
                    }
                }
            }
            snapshot.checksum = toHex(digest.digest());
            try (ResultSet rows = st.executeQuery("PRAGMA integrity_check")) {
                snapshot.integrity = rows.next() ? rows.getString(1) : "missing";
            }
        }
        return snapshot;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) out.append(String.format("%02x", value));
        return out.toString();
    }

    private static final class Snapshot {
        final Set<String> columns = new HashSet<>();
        long rowCount;
        String checksum;
        String integrity;
    }
}
