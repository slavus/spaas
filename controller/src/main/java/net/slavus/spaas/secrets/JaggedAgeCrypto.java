package net.slavus.spaas.secrets;

import com.exceptionfactory.jagged.RecipientStanzaReader;
import com.exceptionfactory.jagged.RecipientStanzaWriter;
import com.exceptionfactory.jagged.framework.stream.StandardDecryptingChannelFactory;
import com.exceptionfactory.jagged.framework.stream.StandardEncryptingChannelFactory;
import com.exceptionfactory.jagged.x25519.X25519RecipientStanzaReaderFactory;
import com.exceptionfactory.jagged.x25519.X25519RecipientStanzaWriterFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;

public class JaggedAgeCrypto implements AgeCrypto {

    @Override
    public byte[] encrypt(byte[] plain, List<String> recipients) {
        try {
            List<RecipientStanzaWriter> writers = new ArrayList<>();
            for (String r : recipients) {
                writers.add(X25519RecipientStanzaWriterFactory.newRecipientStanzaWriter(r));
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (WritableByteChannel ch = new StandardEncryptingChannelFactory()
                    .newEncryptingChannel(Channels.newChannel(out), writers)) {
                ch.write(java.nio.ByteBuffer.wrap(plain));
            }
            return out.toByteArray();
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("age šifriranje nije uspjelo: " + e.getMessage(), e);
        }
    }

    @Override
    public byte[] decrypt(byte[] cipher, String identity) {
        return decryptAny(cipher, List.of(identity));
    }

    /** Svi ključevi idu u jedan prolaz kroz zaglavlje: jagged isprobava svaki čitač nad svakom stanzom. */
    @Override
    public byte[] decryptAny(byte[] cipher, List<String> identities) {
        if (identities.isEmpty()) {
            throw new IllegalArgumentException("nema age ključa za dešifriranje");
        }
        try {
            List<RecipientStanzaReader> readers = new ArrayList<>();
            for (String identity : identities) {
                readers.add(X25519RecipientStanzaReaderFactory.newRecipientStanzaReader(identity));
            }
            try (ReadableByteChannel ch = new StandardDecryptingChannelFactory()
                    .newDecryptingChannel(Channels.newChannel(new ByteArrayInputStream(cipher)), readers);
                    var in = Channels.newInputStream(ch)) {
                return in.readAllBytes();
            }
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("age dešifriranje nije uspjelo: " + e.getMessage(), e);
        }
    }
}
