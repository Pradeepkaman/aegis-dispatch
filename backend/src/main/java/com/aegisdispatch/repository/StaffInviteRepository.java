package com.aegisdispatch.repository;

import com.aegisdispatch.model.StaffInvite;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface StaffInviteRepository extends JpaRepository<StaffInvite, UUID> {
    Optional<StaffInvite> findByTokenHash(String tokenHash);
    List<StaffInvite> findAllByOrderByCreatedAtDesc();
    List<StaffInvite> findByOrgIdOrderByCreatedAtDesc(String orgId);
}
