package org.example.kickstarterauditservice.repository;

import org.example.kickstarterauditservice.model.AuditEntryEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface AuditEntryRepository extends JpaRepository<AuditEntryEntity, UUID> {
}
