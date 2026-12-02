package com.echo.repository;

import com.echo.entity.Scenario;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.Optional;

public interface ScenarioRepository extends JpaRepository<Scenario, Long> {

    Optional<Scenario> findByScenarioName(String scenarioName);

    void deleteByScenarioName(String scenarioName);

    /** CAS Update: Only update if the current status is as expected */
    @Modifying
    @Query("UPDATE Scenario s SET s.currentState = :newState, s.updatedAt = CURRENT_TIMESTAMP, s.version = s.version + 1 " +
           "WHERE s.scenarioName = :name AND s.currentState = :expectedState")
    int updateStateIfMatch(@Param("name") String scenarioName,
                           @Param("expectedState") String expectedState,
                           @Param("newState") String newState);

    /** Bulk reset all non-default scenarios in one SQL statement */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Scenario s SET s.currentState = :state, s.updatedAt = CURRENT_TIMESTAMP, s.version = COALESCE(s.version, 0) + 1 " +
           "WHERE s.currentState <> :state")
    int resetAllStates(@Param("state") String state);

    /** Bulk delete orphan scenarios not referenced by any active rule */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM Scenario s WHERE s.scenarioName NOT IN :activeNames")
    int deleteOrphansNotIn(@Param("activeNames") Collection<String> activeNames);
}
