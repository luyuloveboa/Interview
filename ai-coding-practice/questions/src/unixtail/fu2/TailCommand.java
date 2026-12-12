package unixtail.fu2;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * [FU1 NEW] Command-line front end: tail [-n N | -c N] [-q] FILE...
 *
 * - -n N (default 10) or -c N (not GNU's "+N" from-the-start form); the last one given wins, as in GNU tail. "-n5" and "-n 5" both work.
 * - More than one file: each is preceded by "==> name <==", and every header but the first by a blank
 *   line; -q turns headers off.
 * - A file that cannot be read prints an error on stderr, sets exit code 1, and the other files still run.
 * Reading stdin is out of scope: no files is an error.
 */
public final class TailCommand {
    public record Output(String stdout, String stderr, int exitCode) {}

    private TailCommand() {}

    public static Output execute(String... args) {
        return execute(Tail.DEFAULT_CHUNK, args);
    }

    public static Output execute(int chunk, String... args) {
        boolean bytes = false, quiet = false;
        long count = 10;
        List<String> files = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("-q")) { quiet = true; continue; }
            if (a.startsWith("-n") || a.startsWith("-c")) {
                String value = a.length() > 2 ? a.substring(2) : (i + 1 < args.length ? args[++i] : null);
                String what = a.startsWith("-n") ? "lines" : "bytes";
                if (value == null) return usage("option requires an argument -- '" + a.charAt(1) + "'");
                if (value.startsWith("+")) return usage("'+N' (start at line N) is not supported");
                try {
                    count = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    count = -1;
                }
                if (count < 0) return usage("invalid number of " + what + ": '" + value + "'");
                bytes = what.equals("bytes");
                continue;
            }
            if (a.startsWith("-") && a.length() > 1) return usage("invalid option -- '" + a.substring(1) + "'");
            files.add(a);
        }
        if (files.isEmpty()) return usage("no files given (reading stdin is not supported)");
        if (!bytes && count > Integer.MAX_VALUE) count = Integer.MAX_VALUE;

        StringBuilder out = new StringBuilder(), err = new StringBuilder();
        int exit = 0;
        boolean headers = files.size() > 1 && !quiet, first = true;
        for (String name : files) {
            Path p = Path.of(name);
            byte[] data;
            if (Files.isDirectory(p)) {
                err.append("tail: error reading '").append(name).append("': Is a directory\n");
                exit = 1;
                continue;
            }
            try {
                data = bytes ? Tail.lastBytes(p, count) : Tail.lastLinesBytes(p, (int) count, chunk);
            } catch (NoSuchFileException e) {
                err.append("tail: cannot open '").append(name).append("' for reading: No such file or directory\n");
                exit = 1;
                continue;
            } catch (IOException e) {
                err.append("tail: error reading '").append(name).append("': ").append(e.getMessage()).append('\n');
                exit = 1;
                continue;
            }
            if (headers) {
                if (!first) out.append('\n');
                out.append("==> ").append(name).append(" <==\n");
            }
            first = false;
            out.append(new String(data, StandardCharsets.UTF_8));
        }
        return new Output(out.toString(), err.toString(), exit);
    }

    private static Output usage(String message) {
        return new Output("", "tail: " + message + "\n", 1);
    }
}
