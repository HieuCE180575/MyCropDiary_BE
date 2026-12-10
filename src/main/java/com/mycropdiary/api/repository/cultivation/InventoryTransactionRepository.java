package com.mycropdiary.api.repository.cultivation;

import com.mycropdiary.api.entity.cultivation.InventoryTransaction;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface InventoryTransactionRepository extends JpaRepository<InventoryTransaction, Integer> {
    List<InventoryTransaction> findByReferenceTypeAndReferenceIdOrderByIdAsc(String referenceType, Integer referenceId);
}
