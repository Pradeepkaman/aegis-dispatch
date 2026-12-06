package com.aegisdispatch.repository;

import com.aegisdispatch.model.UserSession;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UserSessionRepository extends JpaRepository<UserSession, UUID> {
    Optional<UserSession> findByRefreshTokenHash(String refreshTokenHash);
    List<UserSession> findByUserIdAndRevokedAtIsNullOrderByLastActiveAtDesc(UUID userId);
    List<UserSession> findByFamilyId(UUID familyId);
    List<UserSession> findByUserId(UUID userId);
}
