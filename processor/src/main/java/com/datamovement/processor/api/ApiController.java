package com.datamovement.processor.api;

import com.datamovement.processor.api.ApiModels.Alert;
import com.datamovement.processor.api.ApiModels.AlertDetail;
import com.datamovement.processor.api.ApiModels.Artifact;
import com.datamovement.processor.api.ApiModels.Event;
import com.datamovement.processor.lineage.LineageGraph;
import com.datamovement.processor.lineage.LineageService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Spring itself answers 400 for a missing, malformed or out-of-range request parameter. */
@RestController
@RequestMapping("/api")
class ApiController {

    private final ApiRepository repository;
    private final LineageService lineage;

    ApiController(ApiRepository repository, LineageService lineage) {
        this.repository = repository;
        this.lineage = lineage;
    }

    @GetMapping("/events")
    List<Event> events(@RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
        return repository.latestEvents(limit);
    }

    @GetMapping("/artifacts")
    List<Artifact> artifacts(@RequestParam String bucket, @RequestParam String key) {
        return repository.versionsOf(bucket, key);
    }

    @GetMapping("/artifacts/{id}")
    Artifact artifact(@PathVariable String id) {
        return repository.artifact(parseId(id)).orElseThrow(ApiController::notFound);
    }

    @GetMapping("/artifacts/{id}/lineage")
    LineageGraph lineage(@PathVariable String id) {
        return lineage.getLineage(artifact(id).id()); // artifact(id) answers 404 for an unknown id
    }

    @GetMapping("/alerts")
    List<Alert> alerts(@RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
        return repository.latestAlerts(limit);
    }

    @GetMapping("/alerts/{id}")
    AlertDetail alert(@PathVariable String id) {
        Alert alert = repository.alert(parseId(id)).orElseThrow(ApiController::notFound);
        return new AlertDetail(alert, lineage.getLineage(alert.artifactId()));
    }

    /** UUID.fromString also accepts short forms such as "1-1-1-1-1", so compare the result with the input. */
    private static UUID parseId(String id) {
        try {
            UUID uuid = UUID.fromString(id);
            if (uuid.toString().equalsIgnoreCase(id)) {
                return uuid;
            }
        } catch (IllegalArgumentException e) {
            // Falls through to the same answer as a short form.
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "id must be a UUID");
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
