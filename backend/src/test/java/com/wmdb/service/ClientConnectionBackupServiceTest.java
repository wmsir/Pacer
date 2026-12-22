package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import com.wmdb.service.ClientConnectionBackupService.BackupDownloadDTO;
import com.wmdb.service.ClientConnectionBackupService.BackupMetaDTO;
import com.wmdb.service.ClientConnectionBackupService.BackupUploadRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class ClientConnectionBackupServiceTest {

    @Autowired
    private ClientConnectionBackupService backupService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void uploadEncryptsAtRestAndIsolatesUsers() {
        String alice = "backup_alice_" + System.nanoTime();
        String bob = "backup_bob_" + System.nanoTime();
        String rawPayload = "{\"format\":\"pacer-connection-bundle\",\"version\":1,\"credentials\":{\"c1\":\"SuperSecretPwd!42\"}}";

        BackupMetaDTO emptyMeta = backupService.getMeta(alice);
        assertFalse(emptyMeta.isExists());
        assertEquals(0L, emptyMeta.getRevision());

        BackupMetaDTO uploaded = backupService.saveBackup(alice, BackupUploadRequest.builder()
                .formatVersion(1)
                .payload(rawPayload)
                .deviceName("Workstation-A")
                .appVersion("0.10.11")
                .projectCount(2)
                .connectionCount(5)
                .credentialCount(4)
                .hasSyncPassphrase(false)
                .build());
        assertTrue(uploaded.isExists());
        assertEquals(1L, uploaded.getRevision());
        assertEquals(5, uploaded.getConnectionCount());
        assertEquals(4, uploaded.getCredentialCount());
        assertNotNull(uploaded.getPayloadSha256());

        // Verify stored DB value is AES-GCM encrypted and contains no plaintext secret
        String storedCipher = jdbcTemplate.queryForObject(
                "SELECT encrypted_payload FROM client_connection_backup WHERE user_identifier = ?",
                String.class,
                alice
        );
        assertNotNull(storedCipher);
        assertTrue(storedCipher.startsWith("GCM:"));
        assertFalse(storedCipher.contains("SuperSecretPwd!42"));

        // Alice can download decrypted payload cleanly
        BackupDownloadDTO dl = backupService.download(alice);
        assertTrue(dl.isExists());
        assertEquals(rawPayload, dl.getPayload());
        assertEquals(uploaded.getPayloadSha256(), dl.getPayloadSha256());

        // Bob cannot see Alice's backup
        assertFalse(backupService.getMeta(bob).isExists());
        assertFalse(backupService.download(bob).isExists());
        assertFalse(backupService.deleteBackup(bob));

        // Second upload increments revision
        BackupMetaDTO updated = backupService.saveBackup(alice, BackupUploadRequest.builder()
                .formatVersion(1)
                .payload(rawPayload + " ")
                .deviceName("Laptop-B")
                .appVersion("0.10.11")
                .projectCount(2)
                .connectionCount(6)
                .credentialCount(5)
                .hasSyncPassphrase(true)
                .build());
        assertEquals(2L, updated.getRevision());
        assertTrue(updated.isHasSyncPassphrase());

        // Delete removes backup cleanly
        assertTrue(backupService.deleteBackup(alice));
        assertFalse(backupService.getMeta(alice).isExists());
    }

    @Test
    void rejectsEmptyAndOversizePayloads() {
        String user = "backup_limit_" + System.nanoTime();
        assertThrows(BusinessException.class, () -> backupService.saveBackup(user, BackupUploadRequest.builder()
                .payload("   ")
                .build()));

        String huge = "x".repeat(ClientConnectionBackupService.MAX_PAYLOAD_BYTES + 16);
        assertThrows(BusinessException.class, () -> backupService.saveBackup(user, BackupUploadRequest.builder()
                .payload(huge)
                .build()));
    }
}
