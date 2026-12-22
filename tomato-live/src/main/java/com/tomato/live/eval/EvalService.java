package com.tomato.live.eval;

import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.Role;
import com.tomato.live.auth.User;
import com.tomato.live.auth.UserRepository;
import com.tomato.live.eval.EvalDtos.*;
import com.tomato.live.location.RiderLocationStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

@Service
@ConditionalOnProperty(name = "app.eval.enabled", havingValue = "true")
public class EvalService {

    private static final double RIDER_SPREAD_KM = 1.5;
    private static final double RESTAURANT_SPREAD_KM = 1.0;
    private static final double CUSTOMER_SPREAD_KM = 2.0;

    private final UserRepository users;
    private final JwtService jwt;
    private final RiderLocationStore locations;

    public EvalService(UserRepository users, JwtService jwt, RiderLocationStore locations) {
        this.users = users;
        this.jwt = jwt;
        this.locations = locations;
    }

    public ActorsResponse create(ActorsRequest req) {
        double lat = req.near().lat();
        double lng = req.near().lng();
        int capacity = req.riderCapacity() != null ? req.riderCapacity() : 2;

        List<User> riders = build(Role.RIDER, "Eval Rider ", count(req.riders()), lat, lng, RIDER_SPREAD_KM);
        riders.forEach(r -> r.setCapacity(capacity));
        List<User> restaurants = build(Role.RESTAURANT, "Eval Restaurant ", count(req.restaurants()), lat, lng, RESTAURANT_SPREAD_KM);
        List<User> customers = build(Role.CUSTOMER, "Eval Customer ", count(req.customers()), lat, lng, CUSTOMER_SPREAD_KM);

        List<User> all = new ArrayList<>(riders);
        all.addAll(restaurants);
        all.addAll(customers);
        users.saveAll(all);                                   // one batch transaction

        // Seed each rider's position as if they had just pinged, so dispatch works even
        // if a test creates orders before sending its first location ping.
        long now = System.currentTimeMillis();
        for (User r : riders) {
            locations.record(r.getId(), r.getLat(), r.getLng(), now);
        }

        return new ActorsResponse(
                riders.stream().map(u -> new RiderActor(u.getId(), jwt.generate(u.getId(), Role.RIDER), capacity)).toList(),
                restaurants.stream().map(u -> new Actor(u.getId(), jwt.generate(u.getId(), Role.RESTAURANT))).toList(),
                customers.stream().map(u -> new Actor(u.getId(), jwt.generate(u.getId(), Role.CUSTOMER))).toList());
    }

    private List<User> build(Role role, String namePrefix, int n, double lat, double lng, double spreadKm) {
        List<User> list = new ArrayList<>(n);
        for (int i = 1; i <= n; i++) {
            double[] p = jitter(lat, lng, spreadKm);
            // no email and no password: eval actors only ever authenticate with their token
            list.add(User.create(namePrefix + i, null, null, role, p[0], p[1]));
        }
        return list;
    }

    /** A random point within radiusKm of (lat, lng). */
    private double[] jitter(double lat, double lng, double radiusKm) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double dist = radiusKm * Math.sqrt(r.nextDouble());
        double angle = r.nextDouble() * 2 * Math.PI;
        double dLat = dist * Math.cos(angle) / 111.32;
        double dLng = dist * Math.sin(angle) / (111.32 * Math.cos(Math.toRadians(lat)));
        return new double[]{lat + dLat, lng + dLng};
    }

    private int count(Integer n) {
        return n == null ? 0 : n;
    }
}