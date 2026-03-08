package com.pluto.entity;

import com.pluto.enums.RiderStatus;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import javax.persistence.*;

@Entity
@Table(name = "rider")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Rider {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "name")
    private String name;

    @Column(name = "phone")
    private String phone;

    @Column(name = "vehicle_id")
    private Long vehicleId;

    @Column(name = "current_location_id")
    private Long currentLocationId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status")
    private RiderStatus status;
}