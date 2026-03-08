package com.pluto.entity;

import com.pluto.enums.VehicleStatus;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import javax.persistence.*;

@Entity
@Table(name = "vehicle")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Vehicle {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "type")
    private String type;

    @Column(name = "plate_number")
    private String plateNumber;

    @Column(name = "hub_id")
    private Long hubId;

    @Column(name = "battery")
    private Long battery;

    @Column(name = "range")
    private Long range;

    @Enumerated(EnumType.STRING)
    @Column(name = "status")
    private VehicleStatus status;
}