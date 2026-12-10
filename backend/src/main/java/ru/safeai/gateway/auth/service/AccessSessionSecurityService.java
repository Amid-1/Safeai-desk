package ru.safeai.gateway.auth.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.safeai.gateway.auth.repository.RefreshTokenRepository;
import ru.safeai.gateway.user.service.UserSecurityStatus;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

/** Authoritative access-session check. Never consults Redis or managed entity state. */
@Service
@RequiredArgsConstructor
public class AccessSessionSecurityService {
    private final RefreshTokenRepository repository;
    private final Clock clock;

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW,
            isolation = Isolation.READ_COMMITTED)
    public Optional<UserSecurityStatus> getStatus(UUID userId, UUID sessionId) {
        return repository.findActiveSessionStatus(userId, sessionId, clock.instant());
    }
}
