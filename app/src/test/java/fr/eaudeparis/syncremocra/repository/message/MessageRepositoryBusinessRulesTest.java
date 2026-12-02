package fr.eaudeparis.syncremocra.repository.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.eaudeparis.syncremocra.db.model.tables.pojos.TracabilitePei;
import fr.eaudeparis.syncremocra.repository.message.model.MessageModel;
import fr.eaudeparis.syncremocra.util.RequestException;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

public class MessageRepositoryBusinessRulesTest {

  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  public void shouldClearAllAnomaliesForControlRealiseAndEnService() {
    assertTrue(
        MessageRepository.shouldClearAllAnomalies(
            "Contrôle périodique - Point eau incendie Controle Réalisé"));
    assertTrue(MessageRepository.shouldClearAllAnomalies("PEI EN SERVICE"));
    assertFalse(MessageRepository.shouldClearAllAnomalies("Intervention PB signaletique"));
    assertFalse(MessageRepository.shouldClearAllAnomalies(null));
  }

  @Test
  public void shouldHandleCibleV18VisiteL04WithoutHydraulicMeasurements() {
    String localVisitType = "PIQP - CONTROLE REALISE";
    TracabilitePei traca = new TracabilitePei();
    traca.setEssaiPressionStatique(BigDecimal.valueOf(2.4d));
    traca.setEssaiPressionDynamique(BigDecimal.valueOf(1.3d));
    traca.setEssaiDebit(BigDecimal.valueOf(90));

    ObjectNode payload =
        MessageRepository.appendHydraulicMeasurementsForMessage(
            mapper.createObjectNode(), traca, "SPECIFIQUE");

    assertEquals("CTP", VisitTypeMapper.toRemocraType(localVisitType));
    assertTrue(MessageRepository.shouldClearAllAnomalies(localVisitType));
    assertFalse(MessageRepository.shouldAppendHydraulicMeasurements("SPECIFIQUE"));
    assertTrue(MessageRepository.shouldAppendHydraulicMeasurements("MANUELLE"));
    assertFalse(payload.has("pression"));
    assertFalse(payload.has("pressionDynamique"));
    assertFalse(payload.has("debit"));
  }

  @Test
  public void shouldAppendHydraulicMeasurementsWhenPresent() {
    TracabilitePei traca = new TracabilitePei();
    traca.setEssaiPressionStatique(BigDecimal.valueOf(2.4d));
    traca.setEssaiPressionDynamique(BigDecimal.valueOf(1.3d));
    traca.setEssaiDebit(BigDecimal.valueOf(90));

    ObjectNode payload =
        MessageRepository.appendHydraulicMeasurementsForMessage(
            mapper.createObjectNode(), traca, "MANUELLE");

    assertTrue(MessageRepository.hasHydraulicMeasurements(traca));
    assertEquals(2.4d, payload.get("pression").asDouble(), 0.0d);
    assertEquals(1.3d, payload.get("pressionDynamique").asDouble(), 0.0d);
    assertEquals(90, payload.get("debit").asInt());
  }

  @Test
  public void shouldKeepPayloadUnchangedWhenHydraulicMeasurementsAreMissing() {
    TracabilitePei traca = new TracabilitePei();
    ObjectNode payload = mapper.createObjectNode();
    payload.put("typeVisite", "NP");

    ObjectNode enrichedPayload =
        MessageRepository.appendHydraulicMeasurementsIfPresent(payload, traca);

    assertFalse(MessageRepository.hasHydraulicMeasurements(traca));
    assertEquals("NP", enrichedPayload.get("typeVisite").asText());
    assertFalse(enrichedPayload.has("pression"));
    assertFalse(enrichedPayload.has("pressionDynamique"));
    assertFalse(enrichedPayload.has("debit"));
  }

  @Test
  public void shouldCreateTemporaryUnavailabilityOnlyForAuthorizedMotifs() {
    assertTrue(
        MessageRepository.shouldCreateTemporaryUnavailability(
            Arrays.asList("APPAREIL A RENOUVELER")));
    assertTrue(
        MessageRepository.shouldCreateTemporaryUnavailability(
            Arrays.asList("ARRET EAU", "INACCESSIBLE : SOUS TERRASSE")));
    assertFalse(MessageRepository.shouldCreateTemporaryUnavailability(Arrays.asList("SANS EAU")));
    assertFalse(
        MessageRepository.shouldCreateTemporaryUnavailability(Arrays.asList("HORS SERVICE")));
    assertFalse(
        MessageRepository.shouldCreateTemporaryUnavailability(Arrays.asList("APPAREIL DETERIORE")));
    assertFalse(
        MessageRepository.shouldCreateTemporaryUnavailability(
            Arrays.asList("APP CHANTIER", "INACCESSIBLE : DANS EMPRISE DE CHANTIER")));
    assertFalse(MessageRepository.shouldCreateTemporaryUnavailability(Collections.emptyList()));
    assertFalse(MessageRepository.shouldCreateTemporaryUnavailability(null));
  }

  @Test
  public void shouldKeepCase17And18MotifsOutOfTemporaryUnavailabilityFlow() {
    assertFalse(MessageRepository.isTemporaryUnavailabilityEligibleMotif("APP CHANTIER"));
    assertFalse(
        MessageRepository.isTemporaryUnavailabilityEligibleMotif(
            "INACCESSIBLE : DANS EMPRISE DE CHANTIER"));
    assertFalse(
        MessageRepository.shouldCreateTemporaryUnavailability(
            Arrays.asList(
                "APP CHANTIER",
                "INACCESSIBLE : DANS EMPRISE DE CHANTIER",
                "INACCESSIBLE : SOUS TERRASSE")));
  }

  @Test
  public void shouldRecognizeDateMajAeAsTemporaryUnavailabilityUpdate() {
    MessageModel message = new MessageModel();
    message.setType("INDISPO_TEMPORAIRE");
    message.setDeclencheur("date_maj_ae");

    assertTrue(MessageRepository.isDateFinArretEauUpdate(message));
  }

  @Test
  public void shouldRetryOnlyVisitMessagesAfterSameMinuteConflict() {
    MessageModel message = new MessageModel();
    message.setType("SPECIFIQUE");

    assertTrue(
        MessageRepository.shouldRetryVisitAfterSameMinuteConflict(
            message, new RequestException(500, "2118", "duplicate visit")));

    message.setType("CARACTERISTIQUES");
    assertFalse(
        MessageRepository.shouldRetryVisitAfterSameMinuteConflict(
            message, new RequestException(500, "2118", "duplicate visit")));
  }

  @Test
  public void shouldShiftVisitDateByOneMinute() {
    ObjectNode payload = mapper.createObjectNode();
    payload.put("date", "2026-11-19 11:00");

    ObjectNode shiftedPayload = MessageRepository.shiftVisitDateByOneMinute(payload);

    assertEquals("2026-11-19 11:01", shiftedPayload.get("date").asText());
    assertEquals("2026-11-19 11:00", payload.get("date").asText());
  }

  @Test
  public void shouldCreateClosureVisitOnlyForTrackedMotifsOtherThanArretEauAlone() {
    assertTrue(MessageRepository.shouldCreateIndispoClosureVisit(Arrays.asList("APP CHANTIER")));
    assertTrue(
        MessageRepository.shouldCreateIndispoClosureVisit(
            Arrays.asList("APP CHANTIER", "ARRET EAU")));
    assertFalse(MessageRepository.shouldCreateIndispoClosureVisit(Arrays.asList("ARRET EAU")));
    assertFalse(MessageRepository.shouldCreateIndispoClosureVisit(Collections.emptyList()));
    assertFalse(MessageRepository.shouldCreateIndispoClosureVisit(null));
  }
}
