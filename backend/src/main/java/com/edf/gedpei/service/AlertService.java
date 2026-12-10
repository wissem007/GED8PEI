package com.edf.gedpei.service;

import com.edf.gedpei.dto.AlertDTO;
import com.edf.gedpei.entity.Alert;
import com.edf.gedpei.entity.Alert.AlertSeverity;
import com.edf.gedpei.entity.Alert.AlertStatus;
import com.edf.gedpei.entity.Alert.AlertType;
import com.edf.gedpei.entity.ServerSoftwareObsolescence;
import com.edf.gedpei.entity.ServerSoftwareObsolescence.ObsolescenceStatus;
import com.edf.gedpei.repository.AlertRepository;
import com.edf.gedpei.repository.ServerSoftwareObsolescenceRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Service pour la gestion des alertes et la detection automatique des non-conformites.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AlertService {

    private final AlertRepository alertRepository;
    private final ServerSoftwareObsolescenceRepository obsolescenceRepository;

    /**
     * Recupere toutes les alertes.
     */
    public List<AlertDTO> getAll() {
        return alertRepository.findAll().stream()
                .map(AlertDTO::fromEntity)
                .toList();
    }

    /**
     * Recupere les alertes actives triees par severite.
     */
    public List<AlertDTO> getActiveAlerts() {
        return alertRepository.findActiveAlertsSortedBySeverity(AlertStatus.ACTIVE).stream()
                .map(AlertDTO::fromEntity)
                .toList();
    }

    /**
     * Filtre les alertes.
     */
    public List<AlertDTO> filter(String status, String severity, String alertType,
                                  String serverName, String environment) {
        AlertStatus alertStatus = null;
        AlertSeverity alertSeverity = null;
        AlertType type = null;

        if (status != null && !status.isBlank()) {
            try {
                alertStatus = AlertStatus.valueOf(status.toUpperCase());
            } catch (IllegalArgumentException e) {
                log.warn("Statut invalide: {}", status);
            }
        }

        if (severity != null && !severity.isBlank()) {
            try {
                alertSeverity = AlertSeverity.valueOf(severity.toUpperCase());
            } catch (IllegalArgumentException e) {
                log.warn("Severite invalide: {}", severity);
            }
        }

        if (alertType != null && !alertType.isBlank()) {
            try {
                type = AlertType.valueOf(alertType.toUpperCase());
            } catch (IllegalArgumentException e) {
                log.warn("Type d'alerte invalide: {}", alertType);
            }
        }

        return alertRepository.filter(
                alertStatus,
                alertSeverity,
                type,
                serverName != null && !serverName.isBlank() ? serverName : null,
                environment != null && !environment.isBlank() ? environment : null
        ).stream()
                .map(AlertDTO::fromEntity)
                .toList();
    }

    /**
     * Recupere les statistiques des alertes.
     */
    public Map<String, Object> getStats() {
        Map<String, Object> stats = new LinkedHashMap<>();

        // Comptages par statut
        stats.put("activeCount", alertRepository.countByStatus(AlertStatus.ACTIVE));
        stats.put("acknowledgedCount", alertRepository.countByStatus(AlertStatus.ACKNOWLEDGED));
        stats.put("resolvedCount", alertRepository.countByStatus(AlertStatus.RESOLVED));

        // Comptages par severite (alertes actives uniquement)
        Map<String, Long> bySeverity = new LinkedHashMap<>();
        for (AlertSeverity sev : AlertSeverity.values()) {
            bySeverity.put(sev.getDisplayName(), alertRepository.countByStatusAndSeverity(AlertStatus.ACTIVE, sev));
        }
        stats.put("bySeverity", bySeverity);

        // Comptages par type (alertes actives)
        Map<String, Long> byType = new LinkedHashMap<>();
        for (Object[] row : alertRepository.countByType(AlertStatus.ACTIVE)) {
            AlertType type = (AlertType) row[0];
            Long count = (Long) row[1];
            byType.put(type.getDisplayName(), count);
        }
        stats.put("byType", byType);

        // Comptages par serveur (top 10)
        List<Map<String, Object>> byServer = new ArrayList<>();
        int count = 0;
        for (Object[] row : alertRepository.countByServer(AlertStatus.ACTIVE)) {
            if (count++ >= 10) break;
            byServer.add(Map.of("server", row[0], "count", row[1]));
        }
        stats.put("byServer", byServer);

        // Comptages par environnement
        Map<String, Long> byEnvironment = new LinkedHashMap<>();
        for (Object[] row : alertRepository.countByEnvironment(AlertStatus.ACTIVE)) {
            byEnvironment.put((String) row[0], (Long) row[1]);
        }
        stats.put("byEnvironment", byEnvironment);

        return stats;
    }

    /**
     * Acquitte une alerte.
     */
    @Transactional
    public AlertDTO acknowledgeAlert(Long id, String username) {
        Alert alert = alertRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Alerte non trouvee: " + id));

        alert.setStatus(AlertStatus.ACKNOWLEDGED);
        alert.setAcknowledgedAt(LocalDateTime.now());
        alert.setAcknowledgedBy(username);

        return AlertDTO.fromEntity(alertRepository.save(alert));
    }

    /**
     * Resout une alerte.
     */
    @Transactional
    public AlertDTO resolveAlert(Long id, String username) {
        Alert alert = alertRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Alerte non trouvee: " + id));

        alert.setStatus(AlertStatus.RESOLVED);
        alert.setResolvedAt(LocalDateTime.now());
        alert.setResolvedBy(username);

        return AlertDTO.fromEntity(alertRepository.save(alert));
    }

    /**
     * Ignore une alerte.
     */
    @Transactional
    public AlertDTO ignoreAlert(Long id) {
        Alert alert = alertRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Alerte non trouvee: " + id));

        alert.setStatus(AlertStatus.IGNORED);
        return AlertDTO.fromEntity(alertRepository.save(alert));
    }

    /**
     * Aligne les alertes sur les donnees d'obsolescence : cree les nouvelles, actualise celles
     * qui restent ouvertes et resout celles qui ne correspondent plus a aucune ligne.
     * Sans donnees d'obsolescence, aucune alerte n'est modifiee.
     */
    @Transactional
    public Map<String, Object> generateAlerts() {
        List<ServerSoftwareObsolescence> obsolescenceData = obsolescenceRepository.findAll();

        // Une alerte par serveur, logiciel et type : on garde la plus severe.
        Map<String, Alert> expected = new LinkedHashMap<>();
        for (ServerSoftwareObsolescence item : obsolescenceData) {
            Alert alert = toAlert(item);
            if (alert != null) {
                expected.merge(alertKey(alert), alert,
                        (kept, other) -> other.getSeverity().compareTo(kept.getSeverity()) < 0 ? other : kept);
            }
        }

        int created = 0;
        int updated = 0;
        int resolved = 0;

        Set<String> alreadyOpen = new HashSet<>();
        List<Alert> open = new ArrayList<>(alertRepository.findByStatus(AlertStatus.ACTIVE));
        open.addAll(alertRepository.findByStatus(AlertStatus.ACKNOWLEDGED));

        for (Alert alert : open) {
            if (obsolescenceData.isEmpty()) break;

            String key = alertKey(alert);
            Alert current = expected.get(key);
            if (current != null && alreadyOpen.add(key)) {
                if (refresh(alert, current)) {
                    alertRepository.save(alert);
                    updated++;
                }
            } else {
                alert.setStatus(AlertStatus.RESOLVED);
                alert.setResolvedAt(LocalDateTime.now());
                alert.setResolvedBy("analyse automatique");
                alertRepository.save(alert);
                resolved++;
            }
        }

        for (Map.Entry<String, Alert> entry : expected.entrySet()) {
            if (!alreadyOpen.contains(entry.getKey())) {
                alertRepository.save(entry.getValue());
                created++;
            }
        }

        int skipped = alreadyOpen.size() - updated;
        log.info("Analyse terminee: {} creees, {} actualisees, {} resolues, {} inchangees",
                created, updated, resolved, skipped);

        return Map.of(
                "created", created,
                "updated", updated,
                "resolved", resolved,
                "skipped", skipped,
                "message", String.format("%d alertes creees, %d actualisees, %d resolues",
                        created, updated, resolved)
        );
    }

    private String alertKey(Alert alert) {
        return alert.getServerName() + "|" + alert.getSoftwareName() + "|" + alert.getAlertType();
    }

    /** Reporte les valeurs a jour sur une alerte ouverte. Renvoie vrai si elle a change. */
    private boolean refresh(Alert alert, Alert current) {
        if (alert.getSeverity() == current.getSeverity()
                && Objects.equals(alert.getEnvironment(), current.getEnvironment())
                && Objects.equals(alert.getCurrentVersion(), current.getCurrentVersion())
                && Objects.equals(alert.getRecommendedVersion(), current.getRecommendedVersion())
                && Objects.equals(alert.getDescription(), current.getDescription())) {
            return false;
        }
        alert.setSeverity(current.getSeverity());
        alert.setEnvironment(current.getEnvironment());
        alert.setCurrentVersion(current.getCurrentVersion());
        alert.setRecommendedVersion(current.getRecommendedVersion());
        alert.setTitle(current.getTitle());
        alert.setDescription(current.getDescription());
        alert.setActionRequired(current.getActionRequired());
        return true;
    }

    /** L'alerte attendue pour une ligne d'obsolescence, ou null si la ligne n'en demande pas. */
    private Alert toAlert(ServerSoftwareObsolescence item) {
        ObsolescenceStatus obsStatus = item.getStatus();

        // Determiner le type d'alerte et la severite en fonction du statut d'obsolescence
        AlertType alertType = null;
        AlertSeverity severity = null;
        String title = null;
        String description = null;
        String actionRequired = null;

        switch (obsStatus) {
            case INTERDITE_CYBER:
                alertType = AlertType.VERSION_INTERDITE;
                severity = AlertSeverity.CRITICAL;
                title = "Version INTERDITE CYBER: " + item.getSoftwareName();
                description = String.format(
                        "Le logiciel %s version %s sur le serveur %s est INTERDIT pour des raisons de cybersecurite.",
                        item.getSoftwareName(), item.getCurrentVersion(), item.getServerName());
                actionRequired = String.format("Mettre a jour vers la version %s immediatement",
                        item.getOsTargetSolutionVersion() != null ? item.getOsTargetSolutionVersion() : "recommandee");
                break;

            case INTERDITE:
                alertType = AlertType.VERSION_INTERDITE;
                severity = AlertSeverity.HIGH;
                title = "Version INTERDITE: " + item.getSoftwareName();
                description = String.format(
                        "Le logiciel %s version %s sur le serveur %s utilise une version interdite.",
                        item.getSoftwareName(), item.getCurrentVersion(), item.getServerName());
                actionRequired = String.format("Planifier la mise a jour vers %s",
                        item.getOsTargetSolutionVersion() != null ? item.getOsTargetSolutionVersion() : "une version autorisee");
                break;

            case OBSOLETE:
                alertType = AlertType.VERSION_OBSOLETE;
                severity = AlertSeverity.HIGH;
                title = "Version OBSOLETE: " + item.getSoftwareName();
                description = String.format(
                        "Le logiciel %s version %s sur le serveur %s est obsolete (fin de support: %s).",
                        item.getSoftwareName(), item.getCurrentVersion(), item.getServerName(),
                        item.getSupportEndDate() != null ? item.getSupportEndDate() : "N/A");
                actionRequired = "Planifier la migration vers une version supportee";
                break;

            case RISQUEE:
                alertType = AlertType.VERSION_RISQUEE;
                severity = AlertSeverity.MEDIUM;
                title = "Version RISQUEE: " + item.getSoftwareName();
                description = String.format(
                        "Le logiciel %s version %s sur le serveur %s presente des risques (fin de support: %s).",
                        item.getSoftwareName(), item.getCurrentVersion(), item.getServerName(),
                        item.getSupportEndDate() != null ? item.getSupportEndDate() : "N/A");
                actionRequired = String.format("Envisager la mise a jour vers %s",
                        item.getOsActualTargetVersion() != null ? item.getOsActualTargetVersion() : "une version plus recente");
                break;

            case TOLEREE:
                // Verifier si la fin de support est proche ou depassee
                LocalDate endOfSupport = parseSupportEnd(item.getSupportEndDate());
                if (endOfSupport != null && endOfSupport.isBefore(LocalDate.now().plusMonths(6))) {
                    boolean passed = endOfSupport.isBefore(LocalDate.now());
                    alertType = passed ? AlertType.FIN_SUPPORT_DEPASSEE : AlertType.FIN_SUPPORT_PROCHE;
                    severity = AlertSeverity.LOW;
                    title = (passed ? "Fin de support depassee: " : "Fin de support proche: ")
                            + item.getSoftwareName();
                    description = String.format(
                            "Le logiciel %s version %s sur le serveur %s %s: %s.",
                            item.getSoftwareName(), item.getCurrentVersion(), item.getServerName(),
                            passed ? "n'est plus supporte depuis" : "arrive en fin de support",
                            item.getSupportEndDate());
                    actionRequired = "Planifier la mise a jour";
                }
                break;

            case TRAJECTOIRE_PRECONISEE:
                // Version en trajectoire - alerte informative
                alertType = AlertType.MISE_A_JOUR_REQUISE;
                severity = AlertSeverity.INFO;
                title = "Mise a jour recommandee: " + item.getSoftwareName();
                description = String.format(
                        "Le logiciel %s version %s sur le serveur %s doit etre mis a jour vers la version preconisee.",
                        item.getSoftwareName(), item.getCurrentVersion(), item.getServerName());
                actionRequired = String.format("Mettre a jour vers %s selon le planning",
                        item.getOsTargetSolutionVersion() != null ? item.getOsTargetSolutionVersion() : "la version preconisee");
                break;

            case PRECONISEE:
                // Version preconisee - pas d'alerte necessaire
                return null;

            default:
                return null;
        }

        if (alertType == null) return null;

        return Alert.builder()
                .alertType(alertType)
                .severity(severity)
                .status(AlertStatus.ACTIVE)
                .serverName(item.getServerName())
                .environment(item.getEnvironment())
                .softwareName(item.getSoftwareName())
                .currentVersion(item.getCurrentVersion())
                .recommendedVersion(item.getOsTargetSolutionVersion())
                .title(title)
                .description(description)
                .actionRequired(actionRequired)
                .build();
    }

    /**
     * Date de fin de support : "dd/MM/yyyy" (exports Prevobs, collectes Windows)
     * ou "T2-2026" (TCD), ramenee alors au debut du dernier mois du trimestre.
     */
    private LocalDate parseSupportEnd(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            if (value.startsWith("T")) {
                String[] parts = value.substring(1).split("-");
                return LocalDate.of(Integer.parseInt(parts[1]), Integer.parseInt(parts[0]) * 3, 1);
            }
            return LocalDate.parse(value.trim(), DateTimeFormatter.ofPattern("dd/MM/yyyy"));
        } catch (Exception e) {
            log.debug("Date de fin de support illisible: {}", value);
            return null;
        }
    }

    /**
     * Supprime toutes les alertes resolues.
     */
    @Transactional
    public long clearResolvedAlerts() {
        List<Alert> resolved = alertRepository.findByStatus(AlertStatus.RESOLVED);
        long count = resolved.size();
        alertRepository.deleteAll(resolved);
        log.info("Suppression de {} alertes resolues", count);
        return count;
    }

    /**
     * Supprime toutes les alertes.
     */
    @Transactional
    public long clearAllAlerts() {
        long count = alertRepository.count();
        alertRepository.deleteAll();
        log.info("Suppression de {} alertes", count);
        return count;
    }

    /**
     * Recupere les types d'alertes disponibles.
     */
    public List<Map<String, String>> getAlertTypes() {
        return Arrays.stream(AlertType.values())
                .map(t -> Map.of(
                        "code", t.name(),
                        "label", t.getDisplayName(),
                        "description", t.getDescription()
                ))
                .collect(Collectors.toList());
    }

    /**
     * Recupere les severites disponibles.
     */
    public List<Map<String, String>> getSeverities() {
        return Arrays.stream(AlertSeverity.values())
                .map(s -> Map.of(
                        "code", s.name(),
                        "label", s.getDisplayName(),
                        "color", s.getColor()
                ))
                .collect(Collectors.toList());
    }

    /**
     * Recupere les statuts disponibles.
     */
    public List<Map<String, String>> getStatuses() {
        return Arrays.stream(AlertStatus.values())
                .map(s -> Map.of(
                        "code", s.name(),
                        "label", s.getDisplayName()
                ))
                .collect(Collectors.toList());
    }
}
