import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Writes the paired JOSM language files from the UTF-8 Korean catalog. */
final class CompileTranslations {
    private static final Pattern ARGUMENT = Pattern.compile("\\{[0-9]+}");
    private static final int PLURAL_SECTION = 0xffff;

    public static void main(String[] args) throws IOException {
        var catalog = Path.of(args[0]);
        var output = Path.of(args[1]);
        var singular = new ArrayList<String[]>();
        var plural = new ArrayList<String[]>();
        var keys = new HashSet<String>();

        int lineNumber = 0;
        for (var line : Files.readAllLines(catalog, StandardCharsets.UTF_8)) {
            lineNumber++;
            if (line.isBlank() || line.startsWith("#")) continue;
            var fields = line.split("\t", -1);
            if ((fields.length != 2 && fields.length != 3) || !keys.add(fields[0])) {
                throw new IOException(catalog + ":" + lineNumber + ": invalid or duplicate translation entry");
            }
            var expected = arguments(fields[0]);
            for (var field : fields) {
                if (field.isBlank() || !arguments(field).equals(expected)) {
                    throw new IOException(catalog + ":" + lineNumber + ": empty text or mismatched format arguments");
                }
            }
            (fields.length == 2 ? singular : plural).add(fields);
        }

        Files.createDirectories(output);
        try (var english = new DataOutputStream(Files.newOutputStream(output.resolve("en.lang")));
                var korean = new DataOutputStream(Files.newOutputStream(output.resolve("ko.lang")))) {
            for (var entry : singular) {
                // Keep JOSM's context separator escaped on the single TSV line.
                var key = entry[0];
                writeText(english, key.startsWith("_:") ? key.replace("\\n", "\n") : key);
                writeText(korean, entry[1]);
            }
            english.writeShort(PLURAL_SECTION);
            korean.writeShort(PLURAL_SECTION);

            for (var entry : plural) {
                english.writeByte(2);
                writeText(english, entry[0]);
                writeText(english, entry[1]);
                korean.writeByte(1);
                writeText(korean, entry[2]);
            }
        }
    }

    private static Set<String> arguments(String pattern) {
        var arguments = new HashSet<String>();
        ARGUMENT.matcher(pattern).results().forEach(match -> arguments.add(match.group()));
        return arguments;
    }

    private static void writeText(DataOutputStream stream, String text) throws IOException {
        var utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length >= PLURAL_SECTION - 1) throw new IOException("Translation is too long");
        stream.writeShort(utf8.length);
        stream.write(utf8);
    }
}
