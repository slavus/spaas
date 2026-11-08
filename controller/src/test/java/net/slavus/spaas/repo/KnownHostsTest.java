package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import net.slavus.spaas.node.SshKeys;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KnownHostsTest {

    @TempDir Path tmp;

    @Test
    void addWritesOpenSshLinesForDefaultAndCustomPort() throws Exception {
        Path file = tmp.resolve("keys/known_hosts");
        PublicKey a = SshKeys.generateEd25519().getPublic();
        PublicKey b = SshKeys.generateEd25519().getPublic();

        KnownHosts.add(file, "git.example.hr", 22, a);
        KnownHosts.add(file, "git.example.hr", 2222, b);

        var lines = Files.readAllLines(file);
        assertEquals("git.example.hr " + PublicKeyEntry.toString(a), lines.get(0));
        assertEquals("[git.example.hr]:2222 " + PublicKeyEntry.toString(b), lines.get(1));
        assertTrue(KnownHosts.contains(file, "git.example.hr", 22));
        assertTrue(KnownHosts.contains(file, "git.example.hr", 2222));
        assertFalse(KnownHosts.contains(file, "git.example.hr", 2200));
        assertFalse(KnownHosts.contains(file, "drugi.example.hr", 22));
        assertTrue(KeyUtils.compareKeys(a, KnownHosts.lookup(file, "git.example.hr", 22).get(0)));
    }

    @Test
    void databaseAcceptsOnlyTheRecordedKey() throws Exception {
        Path file = tmp.resolve("known_hosts");
        PublicKey known = SshKeys.generateEd25519().getPublic();
        PublicKey other = SshKeys.generateEd25519().getPublic();
        KnownHosts.add(file, "git.example.hr", 22, known);
        var db = KnownHosts.database(file);
        var addr = InetSocketAddress.createUnresolved("git.example.hr", 22);

        assertTrue(db.accept("git.example.hr", addr, known, null, null));
        assertFalse(db.accept("git.example.hr", addr, other, null, null), "promijenjeni ključ se odbija");
        assertFalse(db.accept("[git.example.hr]:2222", InetSocketAddress.createUnresolved("git.example.hr", 2222),
                known, null, null), "nepoznati host:port se odbija");
        assertEquals(1, Files.readAllLines(file).size(), "baza nikad ne dopisuje ključeve sama");
    }

    @Test
    void missingFileRejectsEverything() {
        var db = KnownHosts.database(tmp.resolve("nema"));
        PublicKey k = SshKeys.generateEd25519().getPublic();
        assertFalse(db.accept("h", InetSocketAddress.createUnresolved("h", 22), k, null, null));
        assertFalse(Files.exists(tmp.resolve("nema")));
    }
}
