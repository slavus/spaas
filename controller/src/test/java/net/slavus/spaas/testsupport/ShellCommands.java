package net.slavus.spaas.testsupport;

/**
 * Testni SSH poslužitelji dobivaju naredbu kako je šalje {@code SshNodeExecutor}: {@code /bin/sh -c '<naredba>'} s
 * prenosivim navodnicima. {@link #unwrap} vraća izvornu naredbu, da skripte poslužitelja mogu uspoređivati nju.
 */
public final class ShellCommands {

    private static final String PREFIX = "/bin/sh -c '";

    private ShellCommands() {}

    public static String unwrap(String command) {
        if (!command.startsWith(PREFIX) || !command.endsWith("'")) return command;
        String body = command.substring(PREFIX.length(), command.length() - 1);
        return body.replace("'\"'\"'", "'").replace("'\"\\\\\"'", "\\");
    }
}
