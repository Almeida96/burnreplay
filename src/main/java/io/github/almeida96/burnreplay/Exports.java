package io.github.almeida96.burnreplay;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

final class Exports {
    static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final String TOKEN = "__REPORT_BASE64__";

    private Exports() {}

    static void write(Path directory, Report report) throws IOException {
        String template;
        try (var source = Exports.class.getResourceAsStream("/report.html")) {
            if (source == null) throw new IOException("Missing HTML template");
            template = new String(source.readAllBytes(), StandardCharsets.UTF_8);
        }
        int split = template.indexOf(TOKEN);
        if (split < 0) throw new IOException("Invalid HTML template");
        Path target = directory.toAbsolutePath().normalize();
        if (Files.exists(target)) throw new IOException("Output path already exists. Choose a fresh --out path.");
        Files.createDirectories(target.getParent());
        Path stage = Files.createTempDirectory(target.getParent(), ".burnreplay-");
        Path json = stage.resolve("report.json");
        Path html = stage.resolve("report.html");
        try {
            Input.JSON.writeValue(json.toFile(), report);
            Config.check(Files.size(json) <= MAX_BYTES, "Report exceeds 64 MiB. Shorten the replay.");
            try (OutputStream out = Files.newOutputStream(html)) {
                out.write(template.substring(0, split).getBytes(StandardCharsets.UTF_8));
                // Base64 keeps all user strings out of the script source. Encode without holding a second report in memory.
                try (var encoded = Base64.getEncoder().wrap(new java.io.FilterOutputStream(out) {
                    @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); }
                    @Override public void close() throws IOException { flush(); }
                })) {
                    Files.copy(json, encoded);
                }
                out.write(template.substring(split + TOKEN.length()).getBytes(StandardCharsets.UTF_8));
            }
            Files.move(stage, target);
        } finally {
            if (Files.exists(stage)) {
                Files.deleteIfExists(html);
                Files.deleteIfExists(json);
                Files.deleteIfExists(stage);
            }
        }
    }
}
