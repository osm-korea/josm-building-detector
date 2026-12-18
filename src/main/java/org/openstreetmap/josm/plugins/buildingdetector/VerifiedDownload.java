package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

import org.openstreetmap.josm.tools.HttpClient;

final class VerifiedDownload {
    private VerifiedDownload() {
    }

    static void download(URI uri, Path target, long size, String sha256, BooleanSupplier cancelled,
            LongConsumer progress) throws IOException {
        requireVacant(target);
        BuildingInference.checkCancelled(cancelled);
        var client = HttpClient.create(uri.toURL()).useCache(false).setLogAtDebug(true)
                .setConnectTimeout(15_000).setReadTimeout(20_000);
        try {
            var response = client.connect();
            if (response.getResponseCode() != 200) {
                throw new IOException(tr("The download server returned HTTP {0}.", Integer.toString(response.getResponseCode())));
            }
            try (var input = response.getContent()) {
                install(target, input, size, sha256, cancelled, progress);
            }
        } finally {
            client.disconnect();
        }
    }

    static void install(Path target, InputStream input, long size, String sha256,
            BooleanSupplier cancelled, LongConsumer progress) throws IOException {
        requireVacant(target);
        BuildingInference.checkCancelled(cancelled);
        Files.createDirectories(target.getParent());
        var temporary = Files.createTempFile(target.getParent(), "." + target.getFileName() + "-", ".part");
        try {
            var digest = newDigest();
            long written = 0;
            var buffer = new byte[128 * 1024];
            try (var output = Files.newOutputStream(temporary)) {
                while (true) {
                    BuildingInference.checkCancelled(cancelled);
                    int count = input.read(buffer);
                    if (count < 0) break;
                    written += count;
                    if (written > size) throw invalidDownload();
                    digest.update(buffer, 0, count);
                    output.write(buffer, 0, count);
                    progress.accept(written);
                }
            }
            if (written != size || !HexFormat.of().formatHex(digest.digest()).equals(sha256)) {
                throw invalidDownload();
            }
            BuildingInference.checkCancelled(cancelled);
            Files.move(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static boolean matches(Path path, String sha256) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false;
        var digest = newDigest();
        try (var input = new DigestInputStream(Files.newInputStream(path), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest()).equals(sha256);
    }

    private static void requireVacant(Path target) throws FileAlreadyExistsException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static IOException invalidDownload() {
        return new IOException(tr("The downloaded file did not match the expected size or checksum."));
    }
}
