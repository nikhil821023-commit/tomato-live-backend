package com.tomato.live.auth;

import java.util.UUID;

public record AuthUser(UUID id, Role role) {
}