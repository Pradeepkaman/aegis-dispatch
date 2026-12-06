package com.aegisdispatch.repository;

import com.aegisdispatch.model.OtpChallenge;
import org.springframework.data.jpa.repository.JpaRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface OtpChallengeRepository extends JpaRepository<OtpChallenge, UUID> {
    List<OtpChallenge> findByIdentifierOrderByCreatedAtDesc(String identifier);
    long countByIdentifierAndCreatedAtAfter(String identifier, Instant after);
    long countByIpAndCreatedAtAfter(String ip, Instant after);
    long countByCreatedAtAfter(Instant after);
}
