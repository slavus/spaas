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

    /** Novi potvrđeni ključ istog poslužitelja zamjenjuje stari (stari više ne prolazi); drugi retci ostaju. */
    @Test
    void replaceDropsOldKeyForSameHost() throws Exception {
        Path file = tmp.resolve("known_hosts");
        PublicKey old = SshKeys.generateEd25519().getPublic();
        PublicKey other = SshKeys.generateEd25519().getPublic();
        PublicKey fresh = SshKeys.generateEd25519().getPublic();
        KnownHosts.add(file, "git.example.hr", 22, old);
        KnownHosts.add(file, "drugi.example.hr", 22, other);
        KnownHosts.add(file, "git.example.hr", 2222, other);

        KnownHosts.replace(file, "git.example.hr", 22, fresh);

        var keys = KnownHosts.lookup(file, "git.example.hr", 22);
        assertEquals(1, keys.size());
        assertTrue(KeyUtils.compareKeys(fresh, keys.get(0)));
        assertTrue(KnownHosts.contains(file, "drugi.example.hr", 22));
        assertTrue(KnownHosts.contains(file, "git.example.hr", 2222));
        assertEquals(3, Files.readAllLines(file).size());
    }

    /** Redak s više hostova: uklanja se samo uzorak zamijenjenog hosta, ostali hostovi i dalje vjeruju starom ključu. */
    @Test
    void replaceKeepsOtherHostsOnSharedLine() throws Exception {
        Path file = tmp.resolve("known_hosts");
        PublicKey old = SshKeys.generateEd25519().getPublic();
        PublicKey fresh = SshKeys.generateEd25519().getPublic();
        Files.writeString(file, "# ručno\ngit.example.hr,drugi.example.hr,[treci.example.hr]:2222 "
                + PublicKeyEntry.toString(old) + "\n");

        KnownHosts.replace(file, "git.example.hr", 22, fresh);

        var lines = Files.readAllLines(file);
        assertEquals("# ručno", lines.get(0));
        assertEquals("drugi.example.hr,[treci.example.hr]:2222 " + PublicKeyEntry.toString(old), lines.get(1));
        assertTrue(KeyUtils.compareKeys(old, KnownHosts.lookup(file, "drugi.example.hr", 22).get(0)));
        assertTrue(KeyUtils.compareKeys(old, KnownHosts.lookup(file, "treci.example.hr", 2222).get(0)));
        var git = KnownHosts.lookup(file, "git.example.hr", 22);
        assertEquals(1, git.size());
        assertTrue(KeyUtils.compareKeys(fresh, git.get(0)));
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
