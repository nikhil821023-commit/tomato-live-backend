package com.tomato.live.auth;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "users")
@Getter
@Setter
@NoArgsConstructor
public class User {

    @Id
    private UUID id;

    private String name;

    private String email;

    private String passwordHash;

    @Enumerated(EnumType.STRING)
    private Role role;

    /** Restaurant / customer home location (used for dispatch and ETA). */
    private Double lat;
    private Double lng;

    private Instant createdAt;

    private int capacity = 2;

    @Column(updatable = false)
    private int activeLoad;

    @PrePersist
    void onCreate() {
        if (createdAt == null) createdAt = Instant.now();
    }

    public static User create(String name, String email, String passwordHash,
                              Role role, Double lat, Double lng) {
        User u = new User();
        u.id = UUID.randomUUID();
        u.name = name;
        u.email = email;
        u.passwordHash = passwordHash;
        u.role = role;
        u.lat = lat;
        u.lng = lng;
        return u;
    }
}