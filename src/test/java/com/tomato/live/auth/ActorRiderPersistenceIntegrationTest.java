package com.tomato.live.auth;

import com.tomato.live.auth.entity.Actor;
import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.repository.RiderRepository;

import com.tomato.live.support.AbstractIntegrationTest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ActorRiderPersistenceIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private RiderRepository riderRepository;

    @BeforeEach
    void cleanDb() {
        riderRepository.deleteAll();
        actorRepository.deleteAll();
    }

    @Test
    void savesActorAndRiderAndFindsByEmailIgnoreCase() {
        Actor savedActor = actorRepository.save(new Actor(
                Role.RIDER, "Ravi", "ravi@tomato.test", "hashed-pw", 12.97, 77.59
        ));
        riderRepository.save(new Rider(savedActor.getId(), 2));

        Actor found = actorRepository.findByEmailIgnoreCase("RAVI@TOMATO.TEST").orElseThrow();
        Rider rider = riderRepository.findById(savedActor.getId()).orElseThrow();

        assertThat(found.getRole()).isEqualTo(Role.RIDER);
        assertThat(found.getCreatedAt()).isNotNull();
        assertThat(rider.getCapacity()).isEqualTo(2);
        assertThat(rider.getActiveOrders()).isZero();
    }

    @Test
    void databaseCheckConstraintBlocksActiveOrdersExceedingCapacity() {
        Actor savedActor = actorRepository.save(new Actor(
                Role.RIDER, "Meera", "meera@tomato.test", "hashed-pw", 12.97, 77.59
        ));
        Rider rider = riderRepository.saveAndFlush(new Rider(savedActor.getId(), 2));

        rider.setActiveOrders(3);

        assertThatThrownBy(() -> riderRepository.saveAndFlush(rider))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

}
