package evergreen.scoreboard;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import me.clip.placeholderapi.PlaceholderAPI;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;

final class PlaceholderRefreshIntervals {
    private static final String KEY = "placeholderapi-refresh-intervals";
    private static final String DEFAULT_KEY = "default-refresh-interval";
    private static final int DEFAULT_MILLIS = 900;
    private static final long JITTER_MARGIN_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final int MAX_PERSISTED_TOKENS = 40;
    static final String FALLBACK_PLACEHOLDER = "...";
    // PAPI accepts spaces in parameters, but a space before the first underscore ends a candidate.
    private static final Pattern TOKEN = Pattern.compile("%[^%_ ]*(?:_[^%]*)?%");
    private static final Pattern COLOR_CODES = Pattern.compile(
            "(?i)(?:[&\u00a7]#[0-9a-f]{6}|[&\u00a7]x(?:[&\u00a7][0-9a-f]){6}|[&\u00a7][0-9a-fk-or])");

    private record CachedValue(String text, long expiresAt) {}

    private final long defaultNanos;
    private final Map<String, Long> overrides;
    private final Map<UUID, Map<String, CachedValue>> playerValues = new HashMap<>();
    private final Map<UUID, Map<String, String>> lastKnownGood = new HashMap<>();

    private PlaceholderRefreshIntervals(long defaultNanos, Map<String, Long> overrides) {
        this.defaultNanos = defaultNanos;
        this.overrides = overrides;
    }

    static PlaceholderRefreshIntervals load(ConfigurationSection config) throws InvalidConfigurationException {
        ConfigurationSection section = config.getConfigurationSection(KEY);
        if (section == null) {
            if (config.contains(KEY)) {
                throw new InvalidConfigurationException(KEY + " must be a mapping.");
            }
            return new PlaceholderRefreshIntervals(0, Map.of());
        }
        long defaultNanos = readInterval(section, DEFAULT_KEY, DEFAULT_MILLIS);
        Map<String, Long> overrides = new HashMap<>();
        for (String key : section.getKeys(false)) {
            if (DEFAULT_KEY.equals(key)) {
                continue;
            }
            if (!TOKEN.matcher(key).matches() || key.indexOf('_') <= 1) {
                throw new InvalidConfigurationException(KEY + " entries must use PlaceholderAPI tokens such as '%player_name%'.");
            }
            overrides.put(key, readInterval(section, key, 0));
        }
        return new PlaceholderRefreshIntervals(defaultNanos, Map.copyOf(overrides));
    }

    private static long readInterval(ConfigurationSection section, String key, int fallback)
            throws InvalidConfigurationException {
        int millis = section.getInt(key, fallback);
        if ((section.contains(key) && !section.isInt(key)) || millis < 0) {
            throw new InvalidConfigurationException(KEY + "." + key + " must be a nonnegative integer in milliseconds.");
        }
        return TimeUnit.MILLISECONDS.toNanos(millis);
    }

    String resolve(OfflinePlayer player, String text) {
        if (text.indexOf('%') < 0) {
            return text;
        }
        return TOKEN.matcher(text).replaceAll(match -> {
            String token = match.group();
            String value = token.indexOf('_') < 0 ? token : resolveToken(player, token);
            return Matcher.quoteReplacement(value);
        });
    }

    private String resolveToken(OfflinePlayer player, String token) {
        UUID uuid = player.getUniqueId();
        long interval = overrides.getOrDefault(token, defaultNanos);
        long now = interval > 0 ? System.nanoTime() : 0L;
        if (interval > 0) {
            Map<String, CachedValue> values = playerValues.get(uuid);
            if (values != null) {
                CachedValue cached = values.get(token);
                if (cached != null && now - cached.expiresAt() < 0) {
                    return cached.text();
                }
            }
        }

        String value = PlaceholderAPI.setPlaceholders(player, token);
        if (isUnloadedValue(token, value)) {
            // Never cache transient "not loaded" values in the TTL cache so the next tick picks up real data immediately.
            Map<String, String> known = lastKnownGood.get(uuid);
            if (known != null) {
                String cachedGood = known.get(token);
                if (cachedGood != null && !cachedGood.isEmpty()) {
                    return cachedGood;
                }
            }
            return FALLBACK_PLACEHOLDER;
        }

        Map<String, String> known = lastKnownGood.computeIfAbsent(uuid, id -> new HashMap<>());
        if (known.size() < MAX_PERSISTED_TOKENS || known.containsKey(token)) {
            known.put(token, value);
        }

        if (interval > 0) {
            long effectiveInterval = interval - Math.min(JITTER_MARGIN_NANOS, interval / 4);
            playerValues.computeIfAbsent(uuid, id -> new HashMap<>())
                    .put(token, new CachedValue(value, now + effectiveInterval));
        }
        return value;
    }

    static boolean isUnloadedValue(String token, String value) {
        if (value == null) {
            return true;
        }
        String stripped = COLOR_CODES.matcher(value).replaceAll("").trim().toLowerCase(Locale.ROOT);
        if (stripped.equals(token.toLowerCase(Locale.ROOT))) {
            return true;
        }
        if (stripped.contains("not loaded")) {
            return true;
        }
        return stripped.equals("loading")
                || stripped.equals("loading...")
                || stripped.equals("loading data")
                || stripped.equals("loading data...");
    }

    void copyLastKnownGoodFrom(PlaceholderRefreshIntervals previous) {
        if (previous == null) {
            return;
        }
        for (var entry : previous.lastKnownGood.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                lastKnownGood.put(entry.getKey(), new HashMap<>(entry.getValue()));
            }
        }
    }

    void seedFromSerialized(UUID player, String serialized) {
        if (serialized == null || serialized.isEmpty()) {
            return;
        }
        Map<String, String> known = lastKnownGood.computeIfAbsent(player, id -> new HashMap<>());
        for (String line : serialized.split("\n")) {
            int sep = line.indexOf('\t');
            if (sep <= 0 || sep + 1 >= line.length()) {
                continue;
            }
            String token = line.substring(0, sep);
            String value = line.substring(sep + 1);
            if (!isUnloadedValue(token, value) && known.size() < MAX_PERSISTED_TOKENS) {
                known.putIfAbsent(token, value);
            }
        }
    }

    String serializeLastKnownGood(UUID player) {
        Map<String, String> known = lastKnownGood.get(player);
        if (known == null || known.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (var entry : known.entrySet()) {
            if (count >= MAX_PERSISTED_TOKENS) {
                break;
            }
            String token = entry.getKey();
            String value = entry.getValue();
            if (token == null || value == null || isUnloadedValue(token, value)) {
                continue;
            }
            String cleanValue = value.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(token).append('\t').append(cleanValue);
            count++;
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    void removePlayer(UUID player) {
        playerValues.remove(player);
        lastKnownGood.remove(player);
    }
}
