package net.slavus.spaas.provision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.slavus.spaas.provision.Distro.Family;
import org.junit.jupiter.api.Test;

class DistroTest {

    @Test
    void osReleaseParsing() {
        assertEquals(new Distro("ubuntu", "24.04", Family.DEBIAN), Distro.parse("""
                PRETTY_NAME="Ubuntu 24.04.1 LTS"
                NAME="Ubuntu"
                VERSION_ID="24.04"
                VERSION="24.04.1 LTS (Noble Numbat)"
                ID=ubuntu
                ID_LIKE=debian
                """));
        assertEquals(new Distro("ubuntu", "22.04", Family.DEBIAN),
                Distro.parse("ID=ubuntu\nVERSION_ID=\"22.04\"\n"));
        assertEquals(new Distro("debian", "12", Family.DEBIAN), Distro.parse("""
                PRETTY_NAME="Debian GNU/Linux 12 (bookworm)"
                NAME="Debian GNU/Linux"
                VERSION_ID="12"
                ID=debian
                """));
        assertEquals(new Distro("rocky", "9.4", Family.RHEL), Distro.parse("""
                NAME="Rocky Linux"
                VERSION="9.4 (Blue Onyx)"
                ID="rocky"
                ID_LIKE="rhel centos fedora"
                VERSION_ID="9.4"
                """));
        assertEquals(new Distro("almalinux", "9.4", Family.RHEL), Distro.parse("""
                NAME="AlmaLinux"
                ID="almalinux"
                ID_LIKE="rhel centos fedora"
                VERSION_ID="9.4"
                """));
        assertEquals(new Distro("rhel", "9.4", Family.RHEL), Distro.parse("""
                NAME="Red Hat Enterprise Linux"
                ID="rhel"
                ID_LIKE="fedora"
                VERSION_ID="9.4"
                # komentar
                """));
    }

    @Test
    void unsupportedDistroRejected() {
        var e = assertThrows(Distro.UnsupportedDistroException.class,
                () -> Distro.parse("NAME=\"Arch Linux\"\nID=arch\nBUILD_ID=rolling\n"));
        assertTrue(e.getMessage().contains("arch"), e.getMessage());
        assertTrue(e.getMessage().contains("Ubuntu 22.04"), e.getMessage());

        assertThrows(Distro.UnsupportedDistroException.class, () -> Distro.parse("ID=ubuntu\nVERSION_ID=\"20.04\"\n"));
        assertThrows(Distro.UnsupportedDistroException.class, () -> Distro.parse("ID=debian\nVERSION_ID=\"11\"\n"));
        assertThrows(Distro.UnsupportedDistroException.class, () -> Distro.parse("ID=rocky\nVERSION_ID=\"8.10\"\n"));
        assertThrows(Distro.UnsupportedDistroException.class, () -> Distro.parse("ID=rocky\nVERSION_ID=\"10.0\"\n"));
        assertThrows(Distro.UnsupportedDistroException.class, () -> Distro.parse("ID=rhel\nVERSION_ID=\"90\"\n"));
        assertThrows(Distro.UnsupportedDistroException.class, () -> Distro.parse(""));
        assertThrows(Distro.UnsupportedDistroException.class, () -> Distro.parse("ID=rocky\nVERSION_ID=\"9.\"\n"));
        assertThrows(Distro.UnsupportedDistroException.class,
                () -> Distro.parse("ID=rocky\nVERSION_ID=\"9.4; reboot\"\n"));
        assertThrows(Distro.UnsupportedDistroException.class, () -> Distro.parse("ID=rhel\nVERSION_ID=\"9.x\"\n"));
    }

    @Test
    void rejectionMessageDoesNotEchoRawValues() {
        String evil = "arch$(reboot)`id`<script>" + "x".repeat(200);
        var e = assertThrows(Distro.UnsupportedDistroException.class,
                () -> Distro.parse("ID=\"" + evil + "\"\nVERSION_ID=\"1\\n2\"\n"));
        String m = e.getMessage();
        for (String bad : List.of("$(", "`", "<", "\\")) assertFalse(m.contains(bad), m);
        assertTrue(m.length() < 300, m);
        assertTrue(m.contains("arch"), m);
    }
}
