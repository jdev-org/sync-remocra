package fr.eaudeparis.syncremocra.repository.message;

import static fr.eaudeparis.syncremocra.db.model.tables.Message.MESSAGE;
import static fr.eaudeparis.syncremocra.db.model.tables.MotifIndispoActif.MOTIF_INDISPO_ACTIF;
import static fr.eaudeparis.syncremocra.db.model.tables.ReferentielAnomalies.REFERENTIEL_ANOMALIES;
import static fr.eaudeparis.syncremocra.db.model.tables.ReferentielHydrantDiametres.REFERENTIEL_HYDRANT_DIAMETRES;
import static fr.eaudeparis.syncremocra.db.model.tables.ReferentielMarquesModeles.REFERENTIEL_MARQUES_MODELES;
import static fr.eaudeparis.syncremocra.db.model.tables.TracabiliteIndispo.TRACABILITE_INDISPO;
import static fr.eaudeparis.syncremocra.db.model.tables.TracabilitePei.TRACABILITE_PEI;
import static fr.eaudeparis.syncremocra.db.model.tables.TypeErreur.TYPE_ERREUR;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.inject.persist.Transactional;
import fr.eaudeparis.syncremocra.api.ApiEndpoints;
import fr.eaudeparis.syncremocra.db.model.tables.pojos.ReferentielMarquesModeles;
import fr.eaudeparis.syncremocra.db.model.tables.pojos.TracabilitePei;
import fr.eaudeparis.syncremocra.db.model.tables.pojos.TypeErreur;
import fr.eaudeparis.syncremocra.job.NotificationJob;
import fr.eaudeparis.syncremocra.repository.erreur.ErreurRepository;
import fr.eaudeparis.syncremocra.repository.message.model.MessageModel;
import fr.eaudeparis.syncremocra.repository.parametres.ParametresRepository;
import fr.eaudeparis.syncremocra.repository.pei.PeiRepository;
import fr.eaudeparis.syncremocra.repository.typeErreur.model.TypeErreurModel;
import fr.eaudeparis.syncremocra.util.APIAuthentException;
import fr.eaudeparis.syncremocra.util.APIConnectionException;
import fr.eaudeparis.syncremocra.util.InternalException;
import fr.eaudeparis.syncremocra.util.RequestException;
import fr.eaudeparis.syncremocra.util.RequestManager;
import java.net.HttpURLConnection;
import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Map;
import javax.inject.Inject;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MessageRepository {

  private static final DateTimeFormatter VISIT_DATE_FORMATTER =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final String SAME_MINUTE_VISIT_ERROR_CODE = "2118";

  private final DSLContext context;

  private static Logger logger = LoggerFactory.getLogger(MessageRepository.class);

  @Inject private ErreurRepository erreurRepository;

  @Inject
  MessageRepository(DSLContext context) {
    this.context = context;
  }

  @Inject RequestManager requestManager;

  @Inject ApiEndpoints apiEndpoints;

  @Inject PeiRepository peiRepository;

  @Inject ParametresRepository parametresRepository;

  @Inject NotificationJob notificationJob;

  /** Retourne la liste des messages a traiter ou en erreur à rejouer */
  private List<MessageModel> getListeMessages() {
    return context
        .selectFrom(MESSAGE)
        .where(
            MESSAGE
                .STATUT
                .eq("A TRAITER")
                .or(MESSAGE.STATUT.eq("EN ERREUR").and(MESSAGE.SYNCHRONISER.eq(true))))
        .orderBy(MESSAGE.DATE.asc())
        .fetchInto(MessageModel.class);
  }

  /**
   * Traite tous les messages a traiter et en erreur n'ayant pas atteint leur nombre maximum de
   * synchronisations possibles
   */
  @Transactional
  public void traiterMessages() {
    this.parametresRepository.set("FLAG_STATUS_PUSHWORKER", "EN COURS");
    List<MessageModel> messagesATraiter = this.getListeMessages();

    logger.info("Traitement des messages : " + messagesATraiter.size() + " a traiter");

    boolean continuer = true;
    for (int i = 0; i < messagesATraiter.size() && continuer; i++) {
      MessageModel message = messagesATraiter.get(i);
      logger.info("Traitement message " + message.getId());

      ObjectMapper mapper = new ObjectMapper();

      String reference =
          context
              .select(TRACABILITE_PEI.REFERENCE)
              .from(TRACABILITE_PEI)
              .where(TRACABILITE_PEI.ID.equal(message.getId_traca_pei()))
              .fetchOneInto(String.class);

      ObjectNode data = null;
      String path = null;
      String methode = null;
      String statutFinal = "TRAITE";

      try {

        if ("INDISPO_TEMPORAIRE".equalsIgnoreCase(message.getType())) {
          logger.debug("Traitement INDISPO_TEMPORAIRE " + message.getId());
          ObjectNode dataIndispo = this.traiterMessageVisite(message, reference);
          if (dataIndispo != null) {
            data = dataIndispo.get("data").deepCopy();
            path = dataIndispo.get("path").asText();
            methode = dataIndispo.get("methode").asText();
            statutFinal = "A VERIFIER";
          }

        } else if ("CARACTERISTIQUES".equalsIgnoreCase(message.getType())) {
          logger.debug("Traitement CARACTERISTIQUES " + message.getId());
          PeiCaracteristiquesUpdate update =
              this.traiterMessageCaracteristiques(message, reference);
          data = update.getPayload();
          path = update.getPath();
          methode = "PUT";
        } else if ("SPECIFIQUE".equalsIgnoreCase(message.getType())) {
          logger.debug("Traitement SPECIFIQUE " + message.getId());
          data = this.traiterMessageSpecifique(message, reference);
          path = apiEndpoints.peiVisites(reference);
          methode = "POST";
        } else if ("MANUELLE".equalsIgnoreCase(message.getType())) {
          logger.debug("Traitement MANUELLE " + message.getId());
          data = this.traiterMessageManuelle(message, reference);
          path = apiEndpoints.peiVisites(reference);
          methode = "POST";
        }

        ObjectNode trackedData =
            ("SPECIFIQUE".equalsIgnoreCase(message.getType())
                    || "MANUELLE".equalsIgnoreCase(message.getType()))
                ? VisitPayloadTracker.toTrackedPayload(data)
                : data;
        String json = mapper.writeValueAsString(trackedData);
        String requestJson = mapper.writeValueAsString(data);

        context
            .update(MESSAGE)
            .set(MESSAGE.JSON, json)
            .where(MESSAGE.ID.eq(message.getId()))
            .execute();

        /**
         * Envoi à l'API. Si codeRetour -1 (connexion API échouée) ou -2 (authent échouée), l'erreur
         * a déjà été traitée par RequestManager (éventuellement par une ResponseException)
         */
        if (methode != null && path != null && json != null) {
          Integer codeRetour;
          try {
            codeRetour = this.requestManager.sendRequest(methode, path, requestJson);
          } catch (RequestException initialException) {
            if (!shouldRetryVisitAfterSameMinuteConflict(message, initialException)
                || !hasSuccessfulVisitAtSameMinute(reference, message.getId(), data, mapper)) {
              throw initialException;
            }

            data = shiftVisitDateByOneMinute(data);
            trackedData = VisitPayloadTracker.toTrackedPayload(data);
            json = mapper.writeValueAsString(trackedData);
            requestJson = mapper.writeValueAsString(data);
            context
                .update(MESSAGE)
                .set(MESSAGE.JSON, json)
                .where(MESSAGE.ID.eq(message.getId()))
                .execute();
            logger.warn(
                "Rejeu du message {} avec une date de visite decalee d'une minute après l'erreur"
                    + " Remocra 2118",
                message.getId());
            codeRetour = this.requestManager.sendRequest(methode, path, requestJson);
          }

          if (codeRetour != null
              && (codeRetour == HttpURLConnection.HTTP_CREATED
                  || codeRetour == HttpURLConnection.HTTP_OK)) { // Visite créée avec succès

            /**
             * Si le message est à vérifier, on planifie cette vérification à partir de h+1 minute
             * 30 afin d'être certain que le traitement PDI côté remocra a bien pu se lancer et
             * effectuer les modifications en base
             */
            Instant dateVerif = null;
            if ("A VERIFIER".equalsIgnoreCase(statutFinal)) {
              Calendar cal = Calendar.getInstance();
              cal.setTime(new Date());
              cal.add(Calendar.MINUTE, 5);
              cal.add(Calendar.SECOND, 30);
              dateVerif = cal.toInstant();
            }

            context
                .update(MESSAGE)
                .set(MESSAGE.STATUT, statutFinal)
                .set(MESSAGE.SYNCHRONISATIONS, MESSAGE.SYNCHRONISATIONS.add(1))
                .set(MESSAGE.SYNCHRONISER, false)
                .set(
                    MESSAGE.DATE_DEBUT_VERIF,
                    (dateVerif != null)
                        ? dateVerif.atZone(ZoneId.systemDefault()).toLocalDateTime()
                        : null)
                .where(MESSAGE.ID.eq(message.getId()))
                .execute();

            logger.info("Traitement terminé avec succès");
          }
        }

      } catch (JsonProcessingException e) {
        logger.error(
            "Message " + message.getId() + " erreur de création du contenu de la requete", e);
        e.printStackTrace();
      } catch (RequestException
          | InternalException e) { // Erreur renvoyée par l'API ou erreur interne (hors pb authent)

        logger.error("Message " + message.getId() + " erreur echange API", e);

        boolean rejouer = false;

        String codeErreur = null;
        String messageErreur = null;
        if (e instanceof InternalException) {
          codeErreur = ((InternalException) e).getCodeErreur();
          messageErreur = ((InternalException) e).getMessage();
        } else if (e instanceof RequestException) {
          codeErreur = ((RequestException) e).getCodeErreur();
          messageErreur = ((RequestException) e).getMessage();
        }

        // Selon l'erreur rencontrée, on regarde le nombre de synchro max pour
        // déterminer si le
        // message doit être rejoué
        if (codeErreur != null) {
          TypeErreurModel typeErreur =
              context
                  .selectFrom(TYPE_ERREUR)
                  .where(TYPE_ERREUR.CODE.equal(codeErreur.toString()))
                  .fetchOneInto(TypeErreurModel.class);

          if (typeErreur != null
              && message.getSynchronisations() + 1 < typeErreur.getIterations()) {
            rejouer = true;
          } else { // Si n'est pas à rejouer, on ajoute une erreur à notifier
            this.erreurRepository.addError(
                codeErreur.toString(), messageErreur, Long.valueOf(message.getId()));
          }
        }

        context
            .update(MESSAGE)
            .set(MESSAGE.STATUT, "EN ERREUR")
            .set(MESSAGE.SYNCHRONISATIONS, MESSAGE.SYNCHRONISATIONS.add(1))
            .set(MESSAGE.SYNCHRONISER, rejouer)
            .set(MESSAGE.ERREUR, messageErreur)
            .where(MESSAGE.ID.eq(message.getId()))
            .execute();

        logger.info("Traitement terminé, une erreur a été rencontrée");

      } catch (APIConnectionException
          | APIAuthentException e) { // Erreur de connexion à l'API (connexion API ou authent)

        String typeErreur = null;
        if (e instanceof APIConnectionException) {
          typeErreur = "0003";
          logger.info("Erreur de connexion à l'API détectée, fin du traitement des messages");
        } else if (e instanceof APIAuthentException) {
          typeErreur = "0200";
          logger.info("Erreur d'authentification à l'API détectée, fin du traitement des messages");
        }
        String messageErreur =
            context
                .select(TYPE_ERREUR.MESSAGE_ERREUR)
                .from(TYPE_ERREUR)
                .where(TYPE_ERREUR.CODE.eq(typeErreur))
                .fetchOneInto(String.class);
        continuer = false;
        // Nombre de rejeu max pour une erreur de connexion à l'API
        Integer nbSynchroMax =
            context
                .select(TYPE_ERREUR.ITERATIONS)
                .from(TYPE_ERREUR)
                .where(TYPE_ERREUR.CODE.eq(typeErreur))
                .fetchOneInto(Integer.class);

        // Pour ce PEi et tous les PEI restants, on augmente le nombre de
        // synchronisations, et on
        // détermine si on peut les rejouer
        for (int j = i; j < messagesATraiter.size(); j++) {
          MessageModel m = messagesATraiter.get(j);

          boolean rejouer = (m.getSynchronisations() + 1 < nbSynchroMax);
          context
              .update(MESSAGE)
              .set(MESSAGE.STATUT, "EN ERREUR")
              .set(MESSAGE.SYNCHRONISATIONS, MESSAGE.SYNCHRONISATIONS.add(1))
              .set(MESSAGE.SYNCHRONISER, rejouer)
              .set(MESSAGE.ERREUR, messageErreur)
              .where(MESSAGE.ID.eq(m.getId()))
              .execute();

          // Problème de connexion persitant : on informe que les changements n'ont pu
          // être transmis
          if (!rejouer) {
            this.erreurRepository.addError("I1003", messageErreur, Long.valueOf(m.getId()));
          }
        }
        logger.info(
            "Traitement rerminé, une erreur a été rencontrée; mise en erreur des messages"
                + " restants");
      }
    }
    this.parametresRepository.set("FLAG_STATUS_PUSHWORKER", "TERMINE");
  }

  /**
   * Traite les messages concernant les visites
   *
   * @param message Les informations du message
   * @param reference La référence du PEI lié au message
   * @return Les données JSON de mise à jour
   * @throws RequestException Erreur renvoyée par l'API
   * @throws APIConnectionException Impossible de contacter l'API
   * @throws APIAuthentException Impossible de s'authentifier à l'API
   */
  private ObjectNode traiterMessageVisite(MessageModel message, String reference)
      throws APIConnectionException,
          RequestException,
          APIAuthentException,
          JsonProcessingException {

    logger.info("Traitement visite " + message.getId_traca_pei());
    ObjectMapper mapper = new ObjectMapper();
    ObjectNode indispoTemp = mapper.createObjectNode();

    TracabilitePei traca =
        context
            .selectFrom(TRACABILITE_PEI)
            .where(TRACABILITE_PEI.ID.eq(message.getId_traca_pei()))
            .fetchOneInto(TracabilitePei.class);
    List<String> currentIndispoMotifs = getCurrentIndispoMotifs(traca);
    boolean shouldCreateTemporaryUnavailability =
        shouldCreateTemporaryUnavailability(currentIndispoMotifs);

    // On récupère l'éventuelle indispo temporaire en cours
    String indispoEnCours =
        this.requestManager.sendGetRequest(
            apiEndpoints.indispoTemporaire(), IndispoTemporaireMapper.buildSearchParams());
    TypeReference<ArrayList<Map<String, Object>>> typeRef =
        new TypeReference<ArrayList<Map<String, Object>>>() {};
    ArrayList<Map<String, Object>> dataIndispoEnCours = mapper.readValue(indispoEnCours, typeRef);
    Map<String, Object> indispoActive =
        IndispoTemporaireMapper.findActiveIndispo(dataIndispoEnCours, reference);
    List<String> trackedIndispoMotifs = getTrackedIndispoMotifs(reference);

    if (isDateFinArretEauUpdate(message) && indispoActive != null) {
      LocalDateTime dateFinPrevue = getCurrentArretEauDateFin(traca);
      if (dateFinPrevue != null) {
        logger.info("PEI " + reference + " - mise à jour de la date de fin de l'IT ARRET EAU");
        indispoTemp.put("methode", "PUT");
        indispoTemp.put(
            "path",
            apiEndpoints.indispoTemporaire(IndispoTemporaireMapper.getIndispoId(indispoActive)));
        indispoTemp.set(
            "data",
            IndispoTemporaireMapper.buildUpdatePayload(
                mapper, reference, indispoActive, dateFinPrevue));
        return indispoTemp;
      }
      logger.warn("Aucune date_fin_prevue ARRET EAU trouvée pour la traca " + traca.getId());
    }

    // Si Indisponible, on créé une indispo temporaire s'il n'en existe pas déjà une
    // sur ce PEI
    if ("Indisponible".equalsIgnoreCase(traca.getEtat())) {
      if (!shouldCreateTemporaryUnavailability) {
        logger.info(
            "PEI "
                + reference
                + " indisponible - aucun motif ne justifie une indisponibilité temporaire");
        this.remonteeMotifsIndispo(message, reference);
        if (indispoActive != null) {
          logger.info(
              "PEI "
                  + reference
                  + " indisponible - clôture de l'indispo temporaire existante devenue"
                  + " invalide");
          indispoTemp.put("methode", "PUT");
          indispoTemp.put(
              "path",
              apiEndpoints.indispoTemporaire(IndispoTemporaireMapper.getIndispoId(indispoActive)));
          indispoTemp.set(
              "data",
              IndispoTemporaireMapper.buildUpdatePayload(
                  mapper, reference, indispoActive, traca.getDateMajE()));
          return indispoTemp;
        }
        context
            .update(MESSAGE)
            .set(MESSAGE.STATUT, "TRAITE")
            .where(MESSAGE.ID.eq(message.getId()))
            .execute();
      } else if (indispoActive == null) {
        logger.info("PEI " + reference + " indisponible - Création d'une indispo temporaire EDP");
        indispoTemp.put("methode", "POST");
        indispoTemp.put("path", apiEndpoints.indispoTemporaire());
        try {
          LocalDateTime dateFinPrevue = getCurrentArretEauDateFin(traca);
          indispoTemp.set(
              "data",
              IndispoTemporaireMapper.buildCreatePayload(
                  mapper, reference, traca.getDateMajE(), dateFinPrevue));
        } catch (Exception e) {
          logger.error("Le champ date_maj_e présente une anomalie (traca " + traca.getId() + ")");
          throw e;
        }

        this.remonteeMotifsIndispo(message, reference);
        return indispoTemp;
      } else {
        logger.info(
            "PEI "
                + reference
                + " indisponible - Indispo temporaire EDP déjà présente, reprise des nouveaux"
                + " motifs d'indispo");

        this.remonteeMotifsIndispo(message, reference);

        context
            .update(MESSAGE)
            .set(MESSAGE.STATUT, "TRAITE")
            .where(MESSAGE.ID.eq(message.getId()))
            .execute();
      }
    } else if ("Disponible"
        .equalsIgnoreCase(
            traca
                .getEtat())) { // Si disponible, on met fin à l'indispo temporaire active sur ce pei
      if (indispoActive == null) {
        logger.info("PEI " + reference + " disponible - Aucune indispo temporaire EDP active");
        if (!trackedIndispoMotifs.isEmpty()) {
          logger.info(
              "PEI " + reference + " disponible - remontée de la levée des motifs EDP mémorisés");
          this.remonteeMotifsIndispo(message, reference);
        }
        context
            .update(MESSAGE)
            .set(MESSAGE.STATUT, "TRAITE")
            .where(MESSAGE.ID.eq(message.getId()))
            .execute();
      } else {
        logger.info("PEI " + reference + " disponible - Fin de l'indispo temporaire EDP active");
        indispoTemp.put("methode", "PUT");
        indispoTemp.put(
            "path",
            apiEndpoints.indispoTemporaire(IndispoTemporaireMapper.getIndispoId(indispoActive)));

        indispoTemp.set(
            "data",
            IndispoTemporaireMapper.buildUpdatePayload(
                mapper, reference, indispoActive, traca.getDateMajE()));
        if (!trackedIndispoMotifs.isEmpty()) {
          this.remonteeMotifsIndispo(message, reference);
        }
        return indispoTemp;
      }
    }
    return null;
  }

  private List<String> getCurrentIndispoMotifs(TracabilitePei traca) {
    return context
        .select(DSL.upper(TRACABILITE_INDISPO.MOTIF_INDISPO))
        .from(TRACABILITE_INDISPO)
        .where(TRACABILITE_INDISPO.ID_TRACA_PEI.eq(traca.getId().longValue()))
        .fetchInto(String.class);
  }

  private LocalDateTime getCurrentArretEauDateFin(TracabilitePei traca) {
    return context
        .select(TRACABILITE_INDISPO.DATE_FIN_PREVUE)
        .from(TRACABILITE_INDISPO)
        .where(
            TRACABILITE_INDISPO
                .ID_TRACA_PEI
                .eq(traca.getId().longValue())
                .and(TRACABILITE_INDISPO.MOTIF_INDISPO.equalIgnoreCase("ARRET EAU")))
        .orderBy(TRACABILITE_INDISPO.DATE_TRACA.desc())
        .limit(1)
        .fetchOneInto(LocalDateTime.class);
  }

  static boolean isDateFinArretEauUpdate(MessageModel message) {
    return "INDISPO_TEMPORAIRE".equalsIgnoreCase(message.getType())
        && "date_maj_ae".equalsIgnoreCase(message.getDeclencheur());
  }

  static boolean shouldRetryVisitAfterSameMinuteConflict(
      MessageModel message, RequestException exception) {
    return ("SPECIFIQUE".equalsIgnoreCase(message.getType())
            || "MANUELLE".equalsIgnoreCase(message.getType()))
        && SAME_MINUTE_VISIT_ERROR_CODE.equals(exception.getCodeErreur());
  }

  static ObjectNode shiftVisitDateByOneMinute(ObjectNode payload) {
    ObjectNode shiftedPayload = payload.deepCopy();
    LocalDateTime visitDate =
        LocalDateTime.parse(payload.get("date").asText(), VISIT_DATE_FORMATTER);
    shiftedPayload.put("date", visitDate.plusMinutes(1).format(VISIT_DATE_FORMATTER));
    return shiftedPayload;
  }

  private boolean hasSuccessfulVisitAtSameMinute(
      String reference, Integer currentMessageId, ObjectNode payload, ObjectMapper mapper)
      throws JsonProcessingException {
    if (payload == null || !payload.hasNonNull("date")) {
      return false;
    }

    LocalDateTime visitDate =
        LocalDateTime.parse(payload.get("date").asText(), VISIT_DATE_FORMATTER);
    List<String> previousPayloads =
        context
            .select(MESSAGE.JSON)
            .from(MESSAGE)
            .join(TRACABILITE_PEI)
            .on(TRACABILITE_PEI.ID.eq(MESSAGE.ID_TRACA_PEI.cast(Integer.class)))
            .where(
                TRACABILITE_PEI
                    .REFERENCE
                    .eq(reference)
                    .and(MESSAGE.ID.ne(currentMessageId))
                    .and(MESSAGE.TYPE.in("SPECIFIQUE", "MANUELLE"))
                    .and(MESSAGE.STATUT.eq("TRAITE"))
                    .and(MESSAGE.JSON.isNotNull()))
            .fetchInto(String.class);

    for (String previousPayload : previousPayloads) {
      if (previousPayload == null) {
        continue;
      }
      String previousDate = mapper.readTree(previousPayload).path("date").asText(null);
      if (previousDate != null
          && LocalDateTime.parse(previousDate, VISIT_DATE_FORMATTER)
              .withSecond(0)
              .withNano(0)
              .equals(visitDate.withSecond(0).withNano(0))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Récupère les motifs EDP qui ont été précédemment remontés à REMOcRA pour un PEI.
   *
   * @param reference référence du PEI
   * @return motifs d'indisponibilité mémorisés localement
   */
  private List<String> getTrackedIndispoMotifs(String reference) {
    return context
        .select(MOTIF_INDISPO_ACTIF.MOTIF)
        .from(MOTIF_INDISPO_ACTIF)
        .where(MOTIF_INDISPO_ACTIF.REFERENCE.eq(reference))
        .fetchInto(String.class);
  }

  /**
   * En cas de création d'une indispo temporaire, remonte les éventuels motifs d'indispo renseignées
   * dans Remocra via une visite Non Programmee
   *
   * @param message Le message à traiter
   * @param reference La référence du PEI
   * @return Un objet JSON contenant les données de la visite créée dans Remocra
   */
  private ObjectNode remonteeMotifsIndispo(MessageModel message, String reference)
      throws RequestException, APIConnectionException, APIAuthentException {
    ObjectMapper mapper = new ObjectMapper();
    ObjectNode visite = mapper.createObjectNode();
    ArrayNode arrayAnomaliesControlees = mapper.createArrayNode();
    ArrayNode arrayAnomaliesConstatees = mapper.createArrayNode();

    SimpleDateFormat formatter = new SimpleDateFormat("yyyy-MM-dd HH:mm");
    Date dateChangement =
        context
            .select(TRACABILITE_PEI.DATE_MAJ_E)
            .from(MESSAGE)
            .join(TRACABILITE_PEI)
            .on(TRACABILITE_PEI.ID.eq(MESSAGE.ID_TRACA_PEI.cast(Integer.class)))
            .where(MESSAGE.ID.eq(message.getId()))
            .fetchOneInto(Date.class);

    ArrayList<String> anomaliesAControler = new ArrayList<String>();
    ArrayList<String> anomaliesAConstater = new ArrayList<String>();

    boolean updateMotifIndispo = false;
    boolean deleteMotifIndispo = false;
    boolean arretEauEnCours = false;
    boolean ajoutSansEau = false;

    try {
      TracabilitePei traca =
          context
              .selectFrom(TRACABILITE_PEI)
              .where(TRACABILITE_PEI.ID.eq(message.getId_traca_pei()))
              .fetchOneInto(TracabilitePei.class);

      /**
       * Mise en disponible : on retire toutes les anomalies que l'on a indiqué lors de la dernière
       * maj de l'indispo (on se base sur la traca)
       */
      if ("Disponible".equalsIgnoreCase(traca.getEtat())) {

        // Récupération des indispos précédemment remontées
        List<String> motifIndispo =
            context
                .select(MOTIF_INDISPO_ACTIF.MOTIF)
                .from(MOTIF_INDISPO_ACTIF)
                .where(MOTIF_INDISPO_ACTIF.REFERENCE.eq(traca.getReference()))
                .fetchInto(String.class);

        if (!shouldCreateIndispoClosureVisit(motifIndispo)) {
          if (motifIndispo.size() == 1 && "ARRET EAU".equalsIgnoreCase(motifIndispo.get(0))) {
            logger.info(
                "Mise en disponible avec pour seul motif actif ARRET EAU : pas de création de"
                    + " visite");
            context
                .deleteFrom(MOTIF_INDISPO_ACTIF)
                .where(MOTIF_INDISPO_ACTIF.REFERENCE.eq(traca.getReference()))
                .execute();
          }
          return null;
        } else {
          logger.info(
              "Mise en disponible avec des motifs EDP actifs : création de visite de levée");
          /**
           * On remplit le tableau anomaliesAControler à pour confirmer dans la visite que les
           * anomalies ont été controllées mais pas constantées
           */
          for (String code : motifIndispo) {
            anomaliesAControler.add(code);
          }
          // ici on ne return pas le null pour continuer l'execution et descendre a la
          // création de
          // la visite

        }

      } else {
        // Mise en indispo ou modification des motifs d'indispo

        // Récupération des motfis d'indispo envoyés par EDP pour cette synchro
        List<String> motifsIndispo =
            context
                .select(DSL.upper(TRACABILITE_INDISPO.MOTIF_INDISPO))
                .from(TRACABILITE_INDISPO)
                .where(TRACABILITE_INDISPO.ID_TRACA_PEI.eq(traca.getId().longValue()))
                .fetchInto(String.class);

        // Récupération des motifs d'indispo actuellement actifs ajoutés via une
        // précédente
        // synchronisation
        List<String> indispoActif =
            context
                .select(MOTIF_INDISPO_ACTIF.MOTIF)
                .from(MOTIF_INDISPO_ACTIF)
                .where(MOTIF_INDISPO_ACTIF.REFERENCE.eq(traca.getReference()))
                .fetchInto(String.class);

        List<String> anomaliesAjoutees = new ArrayList<String>();
        List<String> anomaliesSupprimees = new ArrayList<String>();

        for (String s : motifsIndispo) {
          if (!indispoActif.contains(s)) {
            anomaliesAjoutees.add(s);
          }
        }
        for (String s : indispoActif) {
          if (!motifsIndispo.contains(s)) {
            anomaliesSupprimees.add(s);
          }
        }

        // Si ARRET EAU en cours, on l'ajoute (ou le maintient) dans la liste des motifs
        // d'indispo
        // actifs.
        if (anomaliesAjoutees.contains("ARRET EAU")
            || (indispoActif.contains("ARRET EAU") && !anomaliesSupprimees.contains("ARRET EAU"))) {
          arretEauEnCours = true;
        }

        /**
         * Si les seules modifications au niveau des motifs d'indispo sont sur des ARRET EAU, on ne
         * cré pas de visite côté Remocra
         */
        if (anomaliesSupprimees.size() == 0
            && anomaliesAjoutees.size() == 1
            && anomaliesAjoutees.indexOf("ARRET EAU") == 0) {
          logger.info("Modification uniquement sur ARRET EAU; pas de création de visite");
          context
              .insertInto(MOTIF_INDISPO_ACTIF)
              .set(MOTIF_INDISPO_ACTIF.REFERENCE, traca.getReference())
              .set(MOTIF_INDISPO_ACTIF.MOTIF, "ARRET EAU")
              .execute();
          return null;
        } else if (anomaliesAjoutees.size() == 0
            && anomaliesSupprimees.size() == 1
            && anomaliesSupprimees.indexOf("ARRET EAU") == 0) {
          logger.info("Modification uniquement sur ARRET EAU; pas de création de visite");
          context
              .deleteFrom(MOTIF_INDISPO_ACTIF)
              .where(
                  MOTIF_INDISPO_ACTIF
                      .REFERENCE
                      .eq(traca.getReference())
                      .and(MOTIF_INDISPO_ACTIF.MOTIF.equalIgnoreCase("ARRET EAU")))
              .execute();
          return null;
        }

        // Si on détecte d'autres modifs sur des motifs autre que ARRET EAU, on créé une
        // visite dans
        // Remocra pour les remonter
        logger.info("Modification autre que uniquement ARRET EAU; création de visite");

        // Reprise des anomalies constatées à cette syncrho
        for (String code : motifsIndispo) {
          anomaliesAControler.add(code);
          anomaliesAConstater.add(code);
        }

        // On ajoute en contrôle les anomalies supprimées (aka constatées lors de la
        // dernière
        // synchro et pas indiquées lors de cette synchro)
        for (String code : indispoActif) {
          if (!anomaliesAControler.contains(code) && !"ARRET EAU".equalsIgnoreCase(code)) {
            anomaliesAControler.add(code);
          }
        }
      }

      updateMotifIndispo = true;

      // Transformation des motifs d'indispo en anomalies BSPP
      List<String> codesBSPPControles =
          context
              .selectDistinct(REFERENTIEL_ANOMALIES.CODE_BSPP)
              .from(REFERENTIEL_ANOMALIES)
              .where(REFERENTIEL_ANOMALIES.CODE_EDP.in(anomaliesAControler))
              .fetchInto(String.class);

      List<String> codesBSPPConstates =
          context
              .selectDistinct(REFERENTIEL_ANOMALIES.CODE_BSPP)
              .from(REFERENTIEL_ANOMALIES)
              .where(REFERENTIEL_ANOMALIES.CODE_EDP.in(anomaliesAConstater))
              .fetchInto(String.class);

      for (String s : codesBSPPControles) {
        arrayAnomaliesControlees.add(s);
      }

      for (String s : codesBSPPConstates) {
        arrayAnomaliesConstatees.add(s);
      }

      if (ajoutSansEau) {
        if (!codesBSPPControles.contains("BSPP_APSE")) {
          arrayAnomaliesControlees.add("BSPP_APSE");
        }
        if (!codesBSPPConstates.contains("BSPP_APSE")) {
          arrayAnomaliesConstatees.add("BSPP_APSE");
        }
      }

      visite.put("typeVisite", "NP");
      visite.put("date", formatter.format(dateChangement));
      visite.set("anomaliesControlees", arrayAnomaliesControlees);
      visite.set("anomaliesConstatees", arrayAnomaliesConstatees);
      visite.put("agent1", "Eau de Paris");

      String json = mapper.writeValueAsString(VisitPayloadTracker.toTrackedPayload(visite));
      logger.info("JSON remontée des motifs d'indispo : " + json);
      context
          .update(MESSAGE)
          .set(MESSAGE.JSON_CREATION_VISITE, json)
          .where(MESSAGE.ID.eq(message.getId()))
          .execute();

      Integer codeRetour =
          this.requestManager.sendRequest("POST", apiEndpoints.peiVisites(reference), json);
      logger.info("Disponibilité: création d'une visite (retour : " + codeRetour + ")");

      // On modifie les motifs d'indispo actifs APRES la création de visite et si elle
      // s'est bien
      // passé
      // pour éviter corrompre le suivi en cas d'échec de la requête
      if (codeRetour == 201) {
        if (updateMotifIndispo) {

          context
              .deleteFrom(MOTIF_INDISPO_ACTIF)
              .where(MOTIF_INDISPO_ACTIF.REFERENCE.eq(traca.getReference()))
              .execute();

          for (String s : anomaliesAConstater) {
            if (!"ARRET EAU".equalsIgnoreCase(s)) {
              context
                  .insertInto(MOTIF_INDISPO_ACTIF)
                  .set(MOTIF_INDISPO_ACTIF.REFERENCE, traca.getReference())
                  .set(MOTIF_INDISPO_ACTIF.MOTIF, s)
                  .execute();
            }
          }
          if (arretEauEnCours) {
            context
                .insertInto(MOTIF_INDISPO_ACTIF)
                .set(MOTIF_INDISPO_ACTIF.REFERENCE, traca.getReference())
                .set(MOTIF_INDISPO_ACTIF.MOTIF, "ARRET EAU")
                .execute();
          }
        } else if (deleteMotifIndispo) {
          context
              .deleteFrom(MOTIF_INDISPO_ACTIF)
              .where(MOTIF_INDISPO_ACTIF.REFERENCE.eq(traca.getReference()))
              .execute();
        }
      }

      return visite;
    } catch (JsonProcessingException e) {
      e.printStackTrace();
    }
    return null;
  }

  /**
   * Traite les messages concernant les données patrimoniales
   *
   * @param message Les informations du message
   * @param reference La référence du PEI
   * @return RequestException Erreur renvoyée par l'API
   * @throws APIConnectionException Impossible de contacter l'API
   * @throws APIAuthentException Impossible de s'authentifier à l'API
   */
  private PeiCaracteristiquesUpdate traiterMessageCaracteristiques(
      MessageModel message, String reference)
      throws APIConnectionException, APIAuthentException, RequestException, InternalException {
    try {
      String dataPeiSpecifique = this.requestManager.sendGetRequest(apiEndpoints.pei(reference));
      String dataPei =
          this.requestManager.sendGetRequest(apiEndpoints.peiCaracteristiques(reference));
      String dataNaturesPibi =
          this.requestManager.sendGetRequest(
              apiEndpoints.referentielNaturesPei(PeiType.PIBI.getApiValue()));
      String dataNaturesPena =
          this.requestManager.sendGetRequest(
              apiEndpoints.referentielNaturesPei(PeiType.PENA.getApiValue()));

      ObjectMapper mapper = new ObjectMapper();
      TypeReference<Map<String, Object>> typeRef = new TypeReference<Map<String, Object>>() {};
      TypeReference<List<Map<String, Object>>> listTypeRef =
          new TypeReference<List<Map<String, Object>>>() {};
      Map<String, Object> dataPeiDetail = mapper.readValue(dataPeiSpecifique, typeRef);
      Map<String, Object> data = mapper.readValue(dataPei, typeRef);
      List<Map<String, Object>> pibiNatures = mapper.readValue(dataNaturesPibi, listTypeRef);
      List<Map<String, Object>> penaNatures = mapper.readValue(dataNaturesPena, listTypeRef);

      TracabilitePei traca =
          context
              .selectFrom(TRACABILITE_PEI)
              .where(TRACABILITE_PEI.ID.eq(message.getId_traca_pei()))
              .fetchOneInto(TracabilitePei.class);

      String codeDiametre =
          context
              .select(REFERENTIEL_HYDRANT_DIAMETRES.CODE_BSPP)
              .from(REFERENTIEL_HYDRANT_DIAMETRES)
              .where(REFERENTIEL_HYDRANT_DIAMETRES.CODE_EDP.eq(String.valueOf(traca.getDiametre())))
              .fetchOneInto(String.class);

      // Code de diamètre fourni null ou ne possédant pas de correspondance dans le
      // référentiel
      if (codeDiametre == null) {
        TypeErreur typeErreur =
            context
                .selectFrom(TYPE_ERREUR)
                .where(TYPE_ERREUR.CODE.equal("I1001"))
                .fetchOneInto(TypeErreur.class);
        throw new InternalException(typeErreur.getCode(), typeErreur.getMessageErreur());
      }
      // Détermination du couple marque/modèle
      String codeModele = null;
      String codeMarque = null;
      if (traca.getModele() != null && traca.getModele().length() > 0) {
        // Requête jooq retournant marque+modele du referentiel
        ReferentielMarquesModeles marqueModele =
            context
                .selectFrom(REFERENTIEL_MARQUES_MODELES)
                .where(
                    REFERENTIEL_MARQUES_MODELES.CODE_MODELE_EDP.equalIgnoreCase(traca.getModele()))
                .fetchOneInto(ReferentielMarquesModeles.class);

        if (marqueModele != null) {
          codeMarque = marqueModele.getCodeMarqueRemocra();
          codeModele = marqueModele.getCodeModeleRemocra();
        } else {
          TypeErreur typeErreur =
              context
                  .selectFrom(TYPE_ERREUR)
                  .where(TYPE_ERREUR.CODE.equal("I1000"))
                  .fetchOneInto(TypeErreur.class);
          throw new InternalException(typeErreur.getCode(), typeErreur.getMessageErreur());
        }
      }

      PeiType peiType = PeiTypeResolver.resolve(dataPeiDetail, pibiNatures, penaNatures);
      if (peiType == null) {
        TypeErreur typeErreur =
            context
                .selectFrom(TYPE_ERREUR)
                .where(TYPE_ERREUR.CODE.equal("I1004"))
                .fetchOneInto(TypeErreur.class);
        throw new InternalException(typeErreur.getCode(), typeErreur.getMessageErreur());
      }

      return PeiCaracteristiquesUpdateFactory.create(
          mapper,
          apiEndpoints,
          peiType,
          reference,
          traca,
          data,
          codeDiametre,
          codeMarque,
          codeModele);

    } catch (JsonProcessingException e) {
      e.printStackTrace();
    }
    return null;
  }

  /**
   * Message lié à une intervention Eau de Paris
   *
   * @param message Message a synchroniser
   * @param reference Référence du PEI
   * @return Un json contenant les données de la visite à envoyer à Remocra
   */
  private ObjectNode traiterMessageSpecifique(MessageModel message, String reference)
      throws APIConnectionException,
          RequestException,
          JsonProcessingException,
          APIAuthentException,
          InternalException {
    ObjectMapper mapper = new ObjectMapper();
    ObjectNode visite = mapper.createObjectNode();

    TracabilitePei traca =
        context
            .selectFrom(TRACABILITE_PEI)
            .where(TRACABILITE_PEI.ID.eq(message.getId_traca_pei()))
            .fetchOneInto(TracabilitePei.class);

    String typeDerniereVisite = traca.getTypeDerniereVisite().toUpperCase();
    String typeVisite = VisitTypeMapper.toRemocraType(typeDerniereVisite);

    if ("CTP".equals(typeVisite)) {
      visite.put("typeVisite", "CTP");
    } else if ((typeDerniereVisite.startsWith("NPQP"))) {
      // Dans le cas d'une NPQP, le comportement attendu est identique à celui d'une
      // intervention manuelle (NP avec anomalies sans débit/pression)
      return this.traiterMessageManuelle(message, reference);
    } else if ("NP".equals(typeVisite)) {
      visite.put("typeVisite", "NP");
    } else {
      TypeErreur typeErreur =
          context
              .selectFrom(TYPE_ERREUR)
              .where(TYPE_ERREUR.CODE.equal("2001"))
              .fetchOneInto(TypeErreur.class);
      throw new InternalException(typeErreur.getCode(), typeErreur.getMessageErreur());
    }

    DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    // Afichage de l'erreur dans les logs
    try {
      visite.put("date", traca.getDateDerniereVisite().format(formatter));
    } catch (Exception e) {
      logger.error(
          "La date de dernière visite du message "
              + message.getId()
              + " (traca "
              + traca.getId()
              + ") présente une anomalie");
      throw e;
    }
    visite.put("agent1", "Eau de Paris");
    visite = this.recuperationAnomalies(visite, traca);
    return visite;
  }

  /**
   * Message lié à une intervention manuelle Eau de Paris
   *
   * @param message Message a synchroniser
   * @param reference Référence du PEI
   * @return Un json contenant les données de la visite à envoyer à Remocra
   */
  private ObjectNode traiterMessageManuelle(MessageModel message, String reference)
      throws APIConnectionException,
          RequestException,
          JsonProcessingException,
          APIAuthentException,
          InternalException {
    ObjectMapper mapper = new ObjectMapper();
    ObjectNode visite = mapper.createObjectNode();

    TracabilitePei traca =
        context
            .selectFrom(TRACABILITE_PEI)
            .where(TRACABILITE_PEI.ID.eq(message.getId_traca_pei()))
            .fetchOneInto(TracabilitePei.class);

    DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    if ((traca.getTypeDerniereVisite() != null
            && traca.getTypeDerniereVisite().toUpperCase().startsWith("NPQP"))
        && !message.getType().toUpperCase().equalsIgnoreCase("MANUELLE")) {
      visite.put("date", traca.getDateDerniereVisite().format(formatter));
    } else {
      visite.put("date", traca.getDateEssai().format(formatter));
    }
    visite.put("typeVisite", "NP");
    visite.put("agent1", "Eau de Paris");
    appendHydraulicMeasurementsForMessage(visite, traca, message.getType());
    visite = this.recuperationAnomalies(visite, traca);
    return visite;
  }

  /**
   * Détermine si le message peut transmettre les mesures hydrauliques d'essai.
   *
   * <p>Le référentiel cible V1.8 réserve ce transfert aux saisies manuelles provenant de {@code
   * date_maj_mj}. Les visites spécifiques, notamment les PIQP, ne transmettent pas les mesures.
   *
   * @param messageType type du message local
   * @return {@code true} uniquement pour un message {@code MANUELLE}
   */
  static boolean shouldAppendHydraulicMeasurements(String messageType) {
    return "MANUELLE".equalsIgnoreCase(messageType);
  }

  /**
   * Ajoute les mesures au payload lorsque le type du message les autorise.
   *
   * @param visitPayload payload de visite à enrichir
   * @param traca ligne de traçabilité source
   * @param messageType type du message local
   * @return payload enrichi ou inchangé
   */
  static ObjectNode appendHydraulicMeasurementsForMessage(
      ObjectNode visitPayload, TracabilitePei traca, String messageType) {
    if (!shouldAppendHydraulicMeasurements(messageType)) {
      return visitPayload;
    }
    return appendHydraulicMeasurementsIfPresent(visitPayload, traca);
  }

  /**
   * Ajoute les mesures hydrauliques à la visite lorsqu'elles sont disponibles dans la traca.
   *
   * @param visitPayload payload de visite à enrichir
   * @param traca ligne de tracabilité source
   * @return payload enrichi, inchangé si aucune mesure n'est disponible
   */
  static ObjectNode appendHydraulicMeasurementsIfPresent(
      ObjectNode visitPayload, TracabilitePei traca) {
    if (!hasHydraulicMeasurements(traca)) {
      return visitPayload;
    }
    visitPayload.put(
        "pression",
        (traca.getEssaiPressionStatique() != null)
            ? traca.getEssaiPressionStatique().doubleValue()
            : null);
    visitPayload.put(
        "pressionDynamique",
        (traca.getEssaiPressionDynamique() != null)
            ? traca.getEssaiPressionDynamique().doubleValue()
            : null);
    visitPayload.put(
        "debit", (traca.getEssaiDebit() != null) ? traca.getEssaiDebit().intValue() : null);
    return visitPayload;
  }

  /**
   * @param traca ligne de tracabilité source
   * @return {@code true} si au moins une mesure hydraulique est disponible
   */
  static boolean hasHydraulicMeasurements(TracabilitePei traca) {
    return traca != null
        && (traca.getEssaiPressionStatique() != null
            || traca.getEssaiPressionDynamique() != null
            || traca.getEssaiDebit() != null);
  }

  /**
   * @param localVisitType type de dernière visite issu de WatGIS
   * @return {@code true} si cette visite doit lever tous les points d'attention
   */
  static boolean shouldClearAllAnomalies(String localVisitType) {
    if (localVisitType == null) {
      return false;
    }
    String normalizedVisitType =
        Normalizer.normalize(localVisitType, Normalizer.Form.NFD)
            .replaceAll("\\p{M}+", "")
            .toUpperCase();
    return normalizedVisitType.contains("EN SERVICE")
        || normalizedVisitType.contains("CONTROLE REALISE");
  }

  /**
   * @param indispoMotifs motifs d'indisponibilité remontés par WatGIS pour une synchro
   * @return {@code true} si au moins un motif justifie une indisponibilité temporaire REMOcRA
   */
  static boolean shouldCreateTemporaryUnavailability(List<String> indispoMotifs) {
    if (indispoMotifs == null || indispoMotifs.isEmpty()) {
      return false;
    }
    for (String indispoMotif : indispoMotifs) {
      if (isTemporaryUnavailabilityEligibleMotif(indispoMotif)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Détermine si une remise en disponibilité doit créer une visite de levée des motifs EDP.
   *
   * @param trackedIndispoMotifs motifs précédemment remontés à REMOcRA
   * @return {@code true} si une visite NP de levée doit être créée
   */
  static boolean shouldCreateIndispoClosureVisit(List<String> trackedIndispoMotifs) {
    if (trackedIndispoMotifs == null || trackedIndispoMotifs.isEmpty()) {
      return false;
    }
    return trackedIndispoMotifs.size() != 1
        || !"ARRET EAU".equalsIgnoreCase(trackedIndispoMotifs.get(0));
  }

  /**
   * @param indispoMotif motif d'indisponibilité source
   * @return {@code true} si ce motif fait partie des seuls cas métier autorisant une IT
   */
  static boolean isTemporaryUnavailabilityEligibleMotif(String indispoMotif) {
    if (indispoMotif == null) {
      return false;
    }
    String normalizedMotif =
        Normalizer.normalize(indispoMotif, Normalizer.Form.NFD)
            .replaceAll("\\p{M}+", "")
            .toUpperCase();
    return normalizedMotif.contains("ARRET EAU") || normalizedMotif.contains("RENOUVEL");
  }

  /**
   * Récupère les anomalies d'un PEI suivant certaines contraintes métier transmises par Eau de
   * Paris
   *
   * @param v ObjectNode contenant les informations de la visite
   * @param traca la ligne de tracabilité du PEI souhaité
   * @return Les données de la visite
   */
  private ObjectNode recuperationAnomalies(ObjectNode v, TracabilitePei traca)
      throws APIConnectionException,
          RequestException,
          JsonProcessingException,
          APIAuthentException,
          InternalException {
    String typeDerniereVisite =
        (traca.getTypeDerniereVisite() != null)
            ? traca.getTypeDerniereVisite().toUpperCase()
            : null;

    ArrayList<String> toutesAnomalies =
        this.peiRepository.getNaturesAnomaliesAccessibles(
            traca.getReference(), v.get("typeVisite").textValue(), false);
    VisitAnomalyMapper.VisitAnomalies anomalies =
        VisitAnomalyMapper.map(typeDerniereVisite, toutesAnomalies, traca.getEtat());

    ObjectMapper mapper = new ObjectMapper();
    ArrayNode arrayAnomaliesControlees = mapper.createArrayNode();
    ArrayNode arrayAnomaliesConstatees = mapper.createArrayNode();
    anomalies.getAnomaliesControlees().forEach(arrayAnomaliesControlees::add);
    anomalies.getAnomaliesConstatees().forEach(arrayAnomaliesConstatees::add);
    v.set("anomaliesControlees", arrayAnomaliesControlees);
    v.set("anomaliesConstatees", arrayAnomaliesConstatees);
    return v;
  }

  /**
   * Si le Pushworker a crash à sa dernière itération, on met tous les messages qui doivent être
   * traités en erreur et on notifie à EDP
   */
  public void handlePushWorkerFailure() {
    logger.warn("PushWorker failure detected, handling messages causing the error");
    // Message d'erreur global
    TypeErreur te =
        context
            .selectFrom(TYPE_ERREUR)
            .where(TYPE_ERREUR.CODE.eq("I0001"))
            .fetchOneInto(TypeErreur.class);
    this.erreurRepository.addError(te.getCode(), te.getMessageErreur(), null);

    // Message d'erreur pour chaque PEI impacté
    for (MessageModel m : this.getListeMessages()) {
      te =
          context
              .selectFrom(TYPE_ERREUR)
              .where(TYPE_ERREUR.CODE.eq("I1004"))
              .fetchOneInto(TypeErreur.class);

      context
          .update(MESSAGE)
          .set(MESSAGE.STATUT, "EN ERREUR")
          .set(MESSAGE.SYNCHRONISATIONS, m.getSynchronisations() + 1)
          .set(MESSAGE.SYNCHRONISER, false)
          .set(MESSAGE.ERREUR, te.getMessageErreur())
          .where(MESSAGE.ID.eq(m.getId()))
          .execute();

      this.erreurRepository.addError(te.getCode(), te.getMessageErreur(), Long.valueOf(m.getId()));
    }

    this.parametresRepository.set("FLAG_STATUS_PUSHWORKER", "TERMINE");
  }
}
