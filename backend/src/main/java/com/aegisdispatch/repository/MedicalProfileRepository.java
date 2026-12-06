package com.aegisdispatch.repository;

import com.aegisdispatch.model.MedicalProfile;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
import java.util.UUID;

public interface MedicalProfileRepository extends JpaRepository<MedicalProfile, UUID> {
    Optional<MedicalProfile> findByUserId(UUID userId);
}
