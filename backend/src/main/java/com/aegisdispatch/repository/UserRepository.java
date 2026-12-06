package com.aegisdispatch.repository;

import com.aegisdispatch.model.User;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
import java.util.UUID;
import java.util.List;

public interface UserRepository extends JpaRepository<User, UUID> {
    Optional<User> findByUsername(String username);
    Optional<User> findByPhone(String phone);
    Optional<User> findByPhoneE164(String phoneE164);
    Optional<User> findByEmailIgnoreCase(String email);
    List<User> findByRole(String role);
    boolean existsByRole(String role);
}
