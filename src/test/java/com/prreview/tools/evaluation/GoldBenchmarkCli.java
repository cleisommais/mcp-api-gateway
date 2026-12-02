package com.prreview.tools.evaluation;

import com.prreview.common.json.Json;
import java.nio.file.Files;
import java.nio.file.Path;

/** Scores a manually adjudicated report manifest; it does not infer semantic correctness. */
public final class GoldBenchmarkCli {
    private GoldBenchmarkCli() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Usage: GoldBenchmarkCli <adjudication.json> <partition>");
        }
        var input = Json.object(Files.readString(Path.of(args[0])));
        var scores = GoldBenchmark.score(Json.list(input.get("cases")), args[1]);
        System.out.println(Json.write(scores));
    }
}
