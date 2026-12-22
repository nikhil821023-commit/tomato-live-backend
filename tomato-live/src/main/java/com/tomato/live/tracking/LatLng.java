package com.tomato.live.tracking;

public record LatLng(double lat, double lng) {

    /** Returns null if either coordinate is missing. */
    public static LatLng ofNullable(Double lat, Double lng) {
        return (lat == null || lng == null) ? null : new LatLng(lat, lng);
    }

    /** Great-circle (haversine) distance in kilometres. */
    public double distanceKm(LatLng o) {
        final double r = 6371.0088;
        double dLat = Math.toRadians(o.lat - lat);
        double dLng = Math.toRadians(o.lng - lng);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat)) * Math.cos(Math.toRadians(o.lat))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }
}