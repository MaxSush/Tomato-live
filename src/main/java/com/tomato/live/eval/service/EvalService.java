package com.tomato.live.eval.service;

import com.tomato.live.auth.entity.Actor;
import com.tomato.live.auth.entity.Rider;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.repository.RiderRepository;
import com.tomato.live.auth.service.JwtService;
import com.tomato.live.eval.dto.EvalActorDto;
import com.tomato.live.eval.dto.EvalActorsRequest;
import com.tomato.live.eval.dto.EvalActorsResponse;
import com.tomato.live.eval.dto.EvalRiderDto;
import com.tomato.live.locations.service.LocationService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class EvalService {

    private static final double GOLDEN_ANGLE_RAD = 2.399963229728653;
    private static final double DEFAULT_LAT = 12.9716;
    private static final double DEFAULT_LNG = 77.5946;

    private final ActorRepository actorRepository;
    private final RiderRepository riderRepository;
    private final JwtService jwtService;
    private final PasswordEncoder passwordEncoder;
    private final LocationService locationService;

    public EvalService(
            ActorRepository actorRepository,
            RiderRepository riderRepository,
            JwtService jwtService,
            PasswordEncoder passwordEncoder, LocationService locationService)
    {
        this.actorRepository = actorRepository;
        this.riderRepository = riderRepository;
        this.jwtService = jwtService;
        this.passwordEncoder = passwordEncoder;
        this.locationService = locationService;
    }

    @Transactional
    public EvalActorsResponse seedActors(EvalActorsRequest request)
    {
        int riderCount = (request.riders() != null) ? request.riders() : 0;
        int restaurantCount = (request.restaurants() != null) ? request.restaurants() : 0;
        int customerCount = (request.customers() != null) ? request.customers() : 0;
        int riderCapacity = (request.riderCapacity() != null) ? request.riderCapacity() : 2;

        double baseLat = (request.near() != null) ? request.near().lat() : DEFAULT_LAT;
        double baseLng = (request.near() != null) ? request.near().lng() : DEFAULT_LNG;

        String batchId = UUID.randomUUID().toString().substring(0, 8);
        String evalPasswordHash = passwordEncoder.encode(UUID.randomUUID().toString());

        List<Actor> actorsToSave = new ArrayList<>(riderCount + restaurantCount + customerCount);
        for (int i = 0; i < riderCount; i++) {
            double[] coords = jitter(baseLat, baseLng, i, 0.0005);
            String email = "rider-%s-%d@eval.tomato.live".formatted(batchId, i + 1);
            actorsToSave.add(new Actor(
                    Role.RIDER, "Eval Rider " + (i + 1), email, evalPasswordHash, coords[0], coords[1]
            ));
        }
        for (int i = 0; i < restaurantCount; i++) {
            double[] coords = jitter(baseLat, baseLng, i, 0.0003);
            String email = "restaurant-%s-%d@eval.tomato.live".formatted(batchId, i + 1);
            actorsToSave.add(new Actor(
                    Role.RESTAURANT, "Eval Restaurant " + (i + 1), email, evalPasswordHash, coords[0], coords[1]
            ));
        }
        for (int i = 0; i < customerCount; i++) {
            double[] coords = jitter(baseLat, baseLng, i, 0.0008);
            String email = "customer-%s-%d@eval.tomato.live".formatted(batchId, i + 1);
            actorsToSave.add(new Actor(
                    Role.CUSTOMER, "Eval Customer " + (i + 1), email, evalPasswordHash, coords[0], coords[1]
            ));
        }

        List<Actor> savedActors = actorRepository.saveAll(actorsToSave);

        List<Actor> savedRiderActors = savedActors.subList(0, riderCount);
        List<Actor> savedRestaurantActors = savedActors.subList(riderCount, riderCount + restaurantCount);
        List<Actor> savedCustomerActors = savedActors.subList(riderCount + restaurantCount, savedActors.size());

        List<Rider> ridersToSave = savedRiderActors.stream()
                .map(actor -> new Rider(actor.getId(), riderCapacity))
                .toList();
        riderRepository.saveAll(ridersToSave);

        List<EvalRiderDto> seededRiders = savedRiderActors.stream()
                .map(actor -> new EvalRiderDto(actor.getId(), jwtService.issueToken(actor.getId(), Role.RIDER), riderCapacity))
                .toList();
        List<EvalActorDto> seededRestaurants = savedRestaurantActors.stream()
                .map(actor -> new EvalActorDto(actor.getId(), jwtService.issueToken(actor.getId(), Role.RESTAURANT)))
                .toList();
        List<EvalActorDto> seededCustomers = savedCustomerActors.stream()
                .map(actor -> new EvalActorDto(actor.getId(), jwtService.issueToken(actor.getId(), Role.CUSTOMER)))
                .toList();

        List<Actor> ridersForRedis = List.copyOf(savedRiderActors);
        Runnable seedRedis = () -> {
            for (Actor riderActor : ridersForRedis) {
                locationService.updateLocation(riderActor.getId(), riderActor.getLat(), riderActor.getLng());
            }
        };

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    seedRedis.run();
                }
            });
        } else {
            seedRedis.run();
        }

        return new EvalActorsResponse(seededRiders, seededRestaurants, seededCustomers);
    }

    private double[] jitter(double baseLat, double baseLng, int index, double stepDeg)
    {
        double radiusDeg = stepDeg * ((index % 30) + 1);
        double angle = index * GOLDEN_ANGLE_RAD;
        double lat = clamp(baseLat + radiusDeg * Math.cos(angle), -85.0, 85.0);
        double lngScale = Math.max(0.1, Math.cos(Math.toRadians(baseLat)));
        double lng = clamp(baseLng + (radiusDeg * Math.sin(angle)) / lngScale, -180.0, 180.0);
        return new double[]{lat, lng};
    }

    private double clamp(double value, double min, double max)
    {
        return Math.clamp(value, min, max);
    }
}
