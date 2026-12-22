package com.tomato.live.auth.repository;

import com.tomato.live.auth.entity.Rider;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface RiderRepository extends JpaRepository<Rider, UUID> {

}
