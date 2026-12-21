package com.stockvision.quant;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Pure item-28 lifecycle state machine and admission policy. */
final class QuantStrategyLifecycle {
    static final String SCHEMA_VERSION = "V12.28-strategy-lifecycle-1";
    static final Set<String> CRITERIA_FIELDS = Set.of(
            "requireResearch", "requireOutsideSample", "requireCostStress", "requireRiskPolicy",
            "requireCandidateReview", "requireDemoRisk", "requireObservationMinimum",
            "requireReconciliation", "livePromotionProhibited");
    static final Set<String> EVIDENCE_FIELDS = Set.of(
            "researchPassed", "outsideSamplePassed", "costStressPassed", "riskPolicyPassed",
            "candidateReviewPassed", "demoRiskApproved", "observationMinimumMet",
            "reconciliationPassed", "liveTradingApproved");

    enum State {
        RESEARCH("研究"),
        CANDIDATE("候选"),
        OBSERVING("模拟观察"),
        PAUSED("暂停"),
        PENDING_MANUAL_REVIEW("待人工评审"),
        RETIRED("淘汰");

        private final String label;

        State(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }

        static State parse(String value) {
            if (value == null || value.isBlank()) return null;
            try {
                return State.valueOf(value.trim().toUpperCase());
            } catch (IllegalArgumentException exception) {
                return null;
            }
        }
    }

    enum EvidenceKind {
        RESEARCH("researchPassed"),
        OUT_OF_SAMPLE("outsideSamplePassed"),
        COST_STRESS("costStressPassed"),
        RISK_POLICY("riskPolicyPassed"),
        CANDIDATE_REVIEW("candidateReviewPassed"),
        DEMO_RISK("demoRiskApproved"),
        OBSERVATION_MINIMUM("observationMinimumMet"),
        RECONCILIATION("reconciliationPassed");

        private final String gateField;

        EvidenceKind(String gateField) {
            this.gateField = gateField;
        }

        String gateField() {
            return gateField;
        }

        static EvidenceKind parse(String value) {
            if (value == null || value.isBlank()) return null;
            try {
                return valueOf(value.trim().toUpperCase());
            } catch (IllegalArgumentException exception) {
                return null;
            }
        }
    }

    record AdmissionCriteria(boolean requireResearch, boolean requireOutsideSample,
                             boolean requireCostStress, boolean requireRiskPolicy,
                             boolean requireCandidateReview, boolean requireDemoRisk,
                             boolean requireObservationMinimum, boolean requireReconciliation,
                             boolean livePromotionProhibited) {
        AdmissionCriteria {
            if (!livePromotionProhibited) {
                throw new IllegalArgumentException("冻结准入条件必须禁止实盘晋级。");
            }
        }
    }

    record AdmissionEvidence(boolean researchPassed, boolean outsideSamplePassed,
                             boolean costStressPassed, boolean riskPolicyPassed,
                             boolean candidateReviewPassed, boolean demoRiskApproved,
                             boolean observationMinimumMet, boolean reconciliationPassed,
                             boolean liveTradingApproved) {
        AdmissionEvidence {
            if (liveTradingApproved) {
                throw new IllegalArgumentException("第 28 项不得批准或开通实盘。");
            }
        }
    }

    private QuantStrategyLifecycle() { }

    static List<State> targets(State state, State pausedFromState) {
        if (state == null || state == State.RETIRED) return List.of();
        EnumSet<State> targets = EnumSet.noneOf(State.class);
        if (state != State.PAUSED) targets.add(State.PAUSED);
        targets.add(State.RETIRED);
        switch (state) {
            case RESEARCH -> targets.add(State.CANDIDATE);
            case CANDIDATE -> targets.add(State.OBSERVING);
            case OBSERVING -> {
                targets.add(State.PENDING_MANUAL_REVIEW);
                targets.remove(State.PAUSED);
                targets.add(State.PAUSED);
            }
            case PENDING_MANUAL_REVIEW -> {
                targets.add(State.OBSERVING);
                targets.remove(State.PAUSED);
                targets.add(State.PAUSED);
            }
            case PAUSED -> {
                if (pausedFromState != null && pausedFromState != State.PAUSED
                        && pausedFromState != State.RETIRED) {
                    targets.add(pausedFromState);
                }
            }
            case RETIRED -> { }
        }
        return List.copyOf(targets);
    }

    static boolean transitionAllowed(State from, State to, State pausedFromState) {
        return from != null && to != null && targets(from, pausedFromState).contains(to);
    }

    static boolean newRiskAllowed(State state, AdmissionCriteria criteria) {
        return state != null && criteria != null && state == State.OBSERVING
                && criteria.livePromotionProhibited();
    }

    static List<String> missingAdmission(State target, AdmissionCriteria criteria,
                                         AdmissionEvidence evidence) {
        if (target == null || criteria == null || evidence == null) {
            return List.of("ADMISSION_EVIDENCE_MISSING");
        }
        return switch (target) {
            case CANDIDATE -> missingResearch(criteria, evidence);
            case OBSERVING -> missingObserving(criteria, evidence);
            case PENDING_MANUAL_REVIEW -> missingReview(criteria, evidence);
            case RESEARCH, PAUSED, RETIRED -> List.of();
        };
    }

    static String gateFailureMessage(State target, List<String> missing) {
        String prefix = switch (target) {
            case CANDIDATE -> "研究检查未全部通过";
            case OBSERVING -> "模拟观察准入条件未全部满足";
            case PENDING_MANUAL_REVIEW -> "人工评审前置证据未全部满足";
            default -> "准入条件未满足";
        };
        return prefix + "：" + String.join("、", missing) + "。";
    }

    private static List<String> missingResearch(AdmissionCriteria criteria,
                                                AdmissionEvidence evidence) {
        java.util.ArrayList<String> missing = new java.util.ArrayList<>();
        if (criteria.requireResearch() && !evidence.researchPassed()) missing.add("researchPassed");
        if (criteria.requireOutsideSample() && !evidence.outsideSamplePassed()) {
            missing.add("outsideSamplePassed");
        }
        if (criteria.requireCostStress() && !evidence.costStressPassed()) {
            missing.add("costStressPassed");
        }
        if (criteria.requireRiskPolicy() && !evidence.riskPolicyPassed()) {
            missing.add("riskPolicyPassed");
        }
        return List.copyOf(missing);
    }

    private static List<String> missingObserving(AdmissionCriteria criteria,
                                                 AdmissionEvidence evidence) {
        java.util.ArrayList<String> missing =
                new java.util.ArrayList<>(missingResearch(criteria, evidence));
        if (criteria.requireCandidateReview() && !evidence.candidateReviewPassed()) {
            missing.add("candidateReviewPassed");
        }
        if (criteria.requireDemoRisk() && !evidence.demoRiskApproved()) {
            missing.add("demoRiskApproved");
        }
        return List.copyOf(missing);
    }

    private static List<String> missingReview(AdmissionCriteria criteria,
                                              AdmissionEvidence evidence) {
        java.util.ArrayList<String> missing =
                new java.util.ArrayList<>(missingObserving(criteria, evidence));
        if (criteria.requireObservationMinimum() && !evidence.observationMinimumMet()) {
            missing.add("observationMinimumMet");
        }
        if (criteria.requireReconciliation() && !evidence.reconciliationPassed()) {
            missing.add("reconciliationPassed");
        }
        return List.copyOf(missing);
    }
}
