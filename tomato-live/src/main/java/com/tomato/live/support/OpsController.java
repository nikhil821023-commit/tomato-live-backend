package com.tomato.live.support;

import com.tomato.live.support.SupportDtos.DelayAssessment;
import com.tomato.live.support.SupportDtos.DelaysResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/ops")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Ops")
public class OpsController {

    private final FactsLoader facts;
    private final DelayClassifier classifier;

    public OpsController(FactsLoader facts, DelayClassifier classifier) {
        this.facts = facts;
        this.classifier = classifier;
    }

    @GetMapping("/delays")
    @Operation(summary = "Delay reasons across all active orders",
            description = "Rule-based classification: PAYMENT_PENDING, RESTAURANT_SLOW, NO_RIDER_NEARBY, "
                    + "OFFERS_NOT_ACCEPTED, RIDER_DELAYED_TO_PICKUP, RIDER_OFFLINE, IN_TRANSIT_DELAY, SLOW_OVERALL.")
    public DelaysResponse delays(@RequestParam(name = "late_only", defaultValue = "false") boolean lateOnly,
                                 @RequestParam(defaultValue = "200") int limit) {
        List<UUID> ids = facts.activeOrderIds(Math.max(1, Math.min(limit, 500)));

        List<DelayAssessment> all = new ArrayList<>();
        for (UUID id : ids) {
            facts.load(id).ifPresent(f -> all.add(classifier.assess(f)));
        }

        Map<String, Long> byCategory = new LinkedHashMap<>();
        all.stream().filter(DelayAssessment::late)
                .forEach(a -> byCategory.merge(a.category().name(), 1L, Long::sum));
        long late = all.stream().filter(DelayAssessment::late).count();

        List<DelayAssessment> shown = lateOnly ? all.stream().filter(DelayAssessment::late).toList() : all;
        return new DelaysResponse(Instant.now(), all.size(), (int) late, byCategory, shown);
    }
}