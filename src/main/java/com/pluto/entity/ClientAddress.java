package com.pluto.entity;

import com.pluto.enums.ClientAddressLabel;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import javax.persistence.*;

@Entity
@Table(name = "client_address")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ClientAddress {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "client_id")
    private Long clientId;

    @Column(name = "location_id")
    private Long locationId;

    @Enumerated(EnumType.STRING)
    @Column(name = "label")
    private ClientAddressLabel label;

    @Column(name = "is_default")
    private Boolean isDefault;
}