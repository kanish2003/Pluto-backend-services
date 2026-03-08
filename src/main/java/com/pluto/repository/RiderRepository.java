package com.pluto.repository;

import com.pluto.entity.Rider;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface RiderRepository extends JpaRepository<Rider, Long> {

    List<Rider> findByStatus(RiderStatus status);

    
}