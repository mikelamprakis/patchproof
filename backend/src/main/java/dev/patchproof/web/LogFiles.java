package dev.patchproof.web;

import dev.patchproof.config.PatchProofProperties;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Serves the end of a log file as plain text. Only files inside the work directory are ever served. */
@Component
public class LogFiles {

    private static final long MAX_LOG_BYTES = 512 * 1024;

    private final Path workDir;

    public LogFiles(PatchProofProperties props) {
        this.workDir = Path.of(props.workDir()).toAbsolutePath().normalize();
    }

    public ResponseEntity<String> tail(String stored) throws IOException {
        Path p = Path.of(stored == null ? "" : stored).toAbsolutePath().normalize();
        if (!p.startsWith(workDir) || !Files.isRegularFile(p)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        long size = Files.size(p);
        try (RandomAccessFile f = new RandomAccessFile(p.toFile(), "r")) {
            long start = Math.max(0, size - MAX_LOG_BYTES);
            f.seek(start);
            byte[] bytes = new byte[(int) (size - start)];
            f.readFully(bytes);
            String text = new String(bytes, StandardCharsets.UTF_8);
            if (start > 0) text = "[… earlier output truncated …]\n" + text.substring(Math.max(0, text.indexOf('\n') + 1));
            return ResponseEntity.ok().contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                    .header("X-Content-Type-Options", "nosniff").body(text);
        }
    }
}
