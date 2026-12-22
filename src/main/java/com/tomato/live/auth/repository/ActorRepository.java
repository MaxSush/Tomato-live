package com.tomato.live.auth.repository;

import com.tomato.live.auth.entity.Actor;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface ActorRepository extends JpaRepository<Actor, UUID> {

    Optional<Actor> findByEmailIgnoreCase(String email);
    boolean existsByEmailIgnoreCase(String email);

}
