package com.jar.flowcapture.bifrost;

import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;

/**
 * What the AI has cost today, worked out from the tokens each reply reports.
 *
 * An estimate: list prices, and only the calls made by this copy of the tool. The gateway's
 * own count is the one that decides, and it may include other uses of the same key.
 */
@Slf4j
@Service
public class SpendLog {

    /** Dollars per million tokens, at list price. */
    private record Price(double in, double cached, double out) {}

    private final Path file;
    private LocalDate day = LocalDate.now();
    private double dollars;
    private long calls;
    /** Spent by the current thread since it started, so that one case can be told from a draft made beside it. */
    private final ThreadLocal<Double> mine = ThreadLocal.withInitial(() -> 0.0);

    public SpendLog() {
        this(Paths.get(System.getProperty("user.home"), ".flow-capture-studio", "spend.json"));
    }

    /** @param file null to keep it in memory only */
    SpendLog(Path file) {
        this.file = file;
        if (file == null || !Files.exists(file)) return;
        try {
            JSONObject saved = new JSONObject(Files.readString(file));
            if (!LocalDate.now().toString().equals(saved.optString("day"))) return;
            dollars = saved.optDouble("dollars", 0);
            calls = saved.optLong("calls");
        } catch (Exception e) {
            log.warn("Could not read today's AI spend: {}", e.getMessage());
        }
    }

    private static Price priceOf(String model) {
        String name = model == null ? "" : model.toLowerCase(java.util.Locale.ROOT);
        if (name.contains("haiku")) return new Price(0.10, 0.01, 0.50);
        if (name.contains("opus")) return new Price(4, 0.20, 20);
        // Also for a model not known here: better a figure that is too high than none.
        return new Price(2, 0.10, 10);
    }

    static double costOf(String model, JSONObject usage) {
        Price price = priceOf(model);
        // Writing to the cache costs a quarter more than plain input.
        return (usage.optLong("input_tokens") * price.in()
                + usage.optLong("cache_creation_input_tokens") * price.in() * 1.25
                + usage.optLong("cache_read_input_tokens") * price.cached()
                + usage.optLong("output_tokens") * price.out()) / 1_000_000;
    }

    void add(String model, JSONObject usage) {
        if (usage == null) return;
        double cost = costOf(model, usage);
        mine.set(mine.get() + cost);
        synchronized (this) {
            newDay();
            dollars += cost;
            calls++;
            save();
        }
    }

    /** What this thread's calls have cost so far; the difference between two readings is the cost of what lay between. */
    public double byThisThread() {
        return mine.get();
    }

    public record Today(double dollars, long calls) {}

    public synchronized Today today() {
        newDay();
        return new Today(dollars, calls);
    }

    private void newDay() {
        if (LocalDate.now().equals(day)) return;
        day = LocalDate.now();
        dollars = 0;
        calls = 0;
    }

    private void save() {
        if (file == null) return;
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, new JSONObject().put("day", day.toString()).put("dollars", dollars).put("calls", calls).toString());
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("Could not save today's AI spend: {}", e.getMessage());
        }
    }
}
