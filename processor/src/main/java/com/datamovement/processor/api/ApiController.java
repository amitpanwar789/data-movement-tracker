package com.datamovement.processor.api;

import com.datamovement.processor.api.ApiModels.Alert;
import com.datamovement.processor.api.ApiModels.AlertDetail;
import com.datamovement.processor.api.ApiModels.Artifact;
import com.datamovement.processor.api.ApiModels.Event;
import com.datamovement.processor.api.ApiModels.File;
import com.datamovement.processor.api.ApiModels.Labelled;
import com.datamovement.processor.api.ApiModels.PolicyRule;
import com.datamovement.processor.ingest.ActivityEvent.Action;
import com.datamovement.processor.lineage.LineageGraph;
import com.datamovement.processor.lineage.LineageService;
import com.datamovement.processor.policy.Policies;
import com.datamovement.processor.policy.Policy.Severity;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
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
    private final Policies policies;

    ApiController(ApiRepository repository, LineageService lineage, Policies policies) {
        this.repository = repository;
        this.lineage = lineage;
        this.policies = policies;
    }

    @GetMapping("/events")
    List<Event> events(@RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit,
                       @RequestParam(required = false) String person,
                       @RequestParam(required = false) Action action) {
        return repository.latestEvents(limit, person, action);
    }

    @GetMapping("/events/{eventId}")
    Event event(@PathVariable String eventId) {
        return repository.event(eventId).orElseThrow(ApiController::notFound);
    }

    @GetMapping("/people")
    List<String> people() {
        return repository.people();
    }

    @GetMapping("/files")
    List<Labelled<File>> files(@RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit,
                               @RequestParam(defaultValue = "") String q,
                               @RequestParam(defaultValue = "false") boolean sensitive) {
        return repository.files(limit, q, sensitive).stream()
                .map(file -> new Labelled<>(file, policies.labelOf(file.bucket())))
                .toList();
    }

    @GetMapping("/artifacts")
    List<Labelled<Artifact>> artifacts(@RequestParam String bucket, @RequestParam String key) {
        return repository.versionsOf(bucket, key).stream().map(this::withLabel).toList();
    }

    @GetMapping("/artifacts/{id}")
    Labelled<Artifact> artifact(@PathVariable String id) {
        return withLabel(repository.artifact(parseId(id)).orElseThrow(ApiController::notFound));
    }

    @GetMapping("/artifacts/{id}/lineage")
    LineageGraph lineage(@PathVariable String id) {
        return lineage.getLineage(artifact(id).item().id()); // artifact(id) answers 404 for an unknown id
    }

    @GetMapping("/alerts")
    List<Alert> alerts(@RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit,
                       @RequestParam(required = false) Severity severity,
                       @RequestParam(required = false) String person,
                       @RequestParam(name = "event_id", required = false) String eventId) {
        return repository.latestAlerts(limit, severity, person, eventId);
    }

    @GetMapping("/alerts/{id}")
    AlertDetail alert(@PathVariable String id) {
        Alert alert = repository.alert(parseId(id)).orElseThrow(ApiController::notFound);
        return new AlertDetail(alert, lineage.getLineage(alert.artifactId()));
    }

    @GetMapping("/policies")
    List<PolicyRule> policies() {
        return policies.all().stream().map(PolicyRule::of).toList();
    }

    private Labelled<Artifact> withLabel(Artifact artifact) {
        // A prompt has no bucket, so it has no label either.
        return new Labelled<>(artifact, artifact.bucket() == null ? null : policies.labelOf(artifact.bucket()));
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

    /** Every query here only reads, so the database can only be objecting to a parameter, such as a NUL character. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<Void> onUnusableParameter() {
        return ResponseEntity.badRequest().build();
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
