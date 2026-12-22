package com.tomato.live.location;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Rider locations in Redis.
 *   riders:geo       GEO set (a sorted set under the hood): member = riderId, position = last ping
 *   riders:lastseen  ZSET: member = riderId, score = last ping time in epoch millis
 * A rider is online if lastseen is within the offline window.
 */
@Component
public class RiderLocationStore {

    private static final String GEO_KEY = "riders:geo";
    private static final String SEEN_KEY = "riders:lastseen";
    private static final byte[] GEO_KEY_B = GEO_KEY.getBytes(StandardCharsets.UTF_8);
    private static final byte[] SEEN_KEY_B = SEEN_KEY.getBytes(StandardCharsets.UTF_8);

    private final StringRedisTemplate redis;
    private final long offlineAfterMs;

    public RiderLocationStore(StringRedisTemplate redis,
                              @Value("${app.location.offline-after-seconds}") long offlineAfterSeconds) {
        this.redis = redis;
        this.offlineAfterMs = offlineAfterSeconds * 1000;
    }

    public record NearbyRider(UUID riderId, double distanceKm, double lat, double lng) {
    }

    public record RiderPosition(UUID riderId, double lat, double lng, Instant lastSeenAt, boolean online) {
    }

    // ----------------------------------------------------------------- write

    /** One pipelined round trip per ping: GEOADD + ZADD. No database involved. */
    public void record(UUID riderId, double lat, double lng, long nowMs) {
        byte[] member = riderId.toString().getBytes(StandardCharsets.UTF_8);
        redis.executePipelined((RedisCallback<Object>) conn -> {
            conn.geoCommands().geoAdd(GEO_KEY_B, new Point(lng, lat), member);   // Point is (x=lng, y=lat)
            conn.zSetCommands().zAdd(SEEN_KEY_B, nowMs, member);
            return null;
        });
    }

    // ------------------------------------------------------------------ read

    /** Online riders within radiusKm of a point, nearest first. */
    public List<NearbyRider> findNearby(double lat, double lng, double radiusKm, int limit) {
        GeoResults<GeoLocation<String>> found = redis.opsForGeo().search(
                GEO_KEY,
                GeoReference.fromCoordinate(lng, lat),
                new Distance(radiusKm, Metrics.KILOMETERS),
                GeoSearchCommandArgs.newGeoSearchArgs()
                        .includeDistance()
                        .includeCoordinates()
                        .sortAscending()
                        .limit(limit));
        if (found == null || found.getContent().isEmpty()) {
            return List.of();
        }

        List<GeoResult<GeoLocation<String>>> hits = found.getContent();
        List<String> ids = hits.stream().map(h -> h.getContent().getName()).toList();
        List<Double> lastSeen = lastSeenScores(ids);

        long cutoff = System.currentTimeMillis() - offlineAfterMs;
        List<NearbyRider> result = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            Double seen = lastSeen.get(i);
            if (seen == null || seen < cutoff) continue;       // stale: sweeper has not removed it yet
            GeoResult<GeoLocation<String>> h = hits.get(i);
            Point p = h.getContent().getPoint();
            result.add(new NearbyRider(
                    UUID.fromString(h.getContent().getName()),
                    h.getDistance().in(Metrics.KILOMETERS).getValue(),
                    p.getY(), p.getX()));
        }
        return result;
    }

    public Optional<RiderPosition> position(UUID riderId) {
        String member = riderId.toString();
        Double seen = redis.opsForZSet().score(SEEN_KEY, member);
        if (seen == null) return Optional.empty();

        List<Point> points = redis.opsForGeo().position(GEO_KEY, member);
        if (points == null || points.isEmpty() || points.get(0) == null) return Optional.empty();

        Point p = points.get(0);
        long seenMs = seen.longValue();
        boolean online = System.currentTimeMillis() - seenMs <= offlineAfterMs;
        return Optional.of(new RiderPosition(riderId, p.getY(), p.getX(), Instant.ofEpochMilli(seenMs), online));
    }

    public boolean isOnline(UUID riderId) {
        Double seen = redis.opsForZSet().score(SEEN_KEY, riderId.toString());
        return seen != null && System.currentTimeMillis() - seen.longValue() <= offlineAfterMs;
    }

    // --------------------------------------------------------------- cleanup

    /** Removes riders silent for longer than the offline window. Returns how many were removed. */
    public int removeOffline() {
        long cutoff = System.currentTimeMillis() - offlineAfterMs;
        Set<String> stale = redis.opsForZSet().rangeByScore(SEEN_KEY, 0, cutoff);
        if (stale == null || stale.isEmpty()) return 0;
        redis.opsForGeo().remove(GEO_KEY, stale.toArray(new String[0]));
        redis.opsForZSet().remove(SEEN_KEY, stale.toArray());
        return stale.size();
    }

    // --------------------------------------------------------------- helpers

    /** Last-seen score for many riders in a single pipelined round trip. */
    private List<Double> lastSeenScores(List<String> ids) {
        List<Object> raw = redis.executePipelined((RedisCallback<Object>) conn -> {
            for (String id : ids) {
                conn.zSetCommands().zScore(SEEN_KEY_B, id.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });
        List<Double> scores = new ArrayList<>(ids.size());
        for (Object o : raw) {
            scores.add(o instanceof Double d ? d : null);
        }
        return scores;
    }
}