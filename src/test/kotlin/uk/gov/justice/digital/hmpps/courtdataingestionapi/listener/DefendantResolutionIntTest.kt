package uk.gov.justice.digital.hmpps.courtdataingestionapi.listener

import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.await
import org.awaitility.kotlin.matches
import org.awaitility.kotlin.untilAsserted
import org.awaitility.kotlin.untilCallTo
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.web.util.UriUtils
import uk.gov.justice.digital.hmpps.courtdataingestionapi.entity.MatchOutcome
import uk.gov.justice.digital.hmpps.courtdataingestionapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.courtdataingestionapi.integration.wiremock.CorePersonApiExtension
import uk.gov.justice.digital.hmpps.courtdataingestionapi.integration.wiremock.HmctsCourtDefendantApiExtension
import uk.gov.justice.digital.hmpps.courtdataingestionapi.integration.wiremock.HmctsCourtScheduleApiExtension
import uk.gov.justice.digital.hmpps.courtdataingestionapi.model.hmctsapi.DefendantDetails
import uk.gov.justice.digital.hmpps.courtdataingestionapi.repository.CourtCaseDefendantRepository
import uk.gov.justice.digital.hmpps.courtdataingestionapi.service.CourtCaseDefendantService
import uk.gov.justice.hmpps.sqs.countMessagesOnQueue
import java.time.LocalDate
import java.util.UUID

class DefendantResolutionIntTest : IntegrationTestBase() {

  @Autowired
  private lateinit var courtCaseDefendantRepository: CourtCaseDefendantRepository

  @Autowired
  private lateinit var courtCaseDefendantService: CourtCaseDefendantService

  private val dob = LocalDate.of(1990, 6, 1)

  @Test
  fun `resolves the person on defendant_id when the store yields a single defendant`() {
    val masterDefendantId = UUID.randomUUID()
    val defendantId = UUID.randomUUID()
    HmctsCourtDefendantApiExtension.hmctsCourtDefendantApi.stubDefendants(
      CASE_REFERENCE,
      listOf(DefendantDetails(defendantId, masterDefendantId, "Some One", dob)),
    )
    CorePersonApiExtension.corePersonApi.stubCommonPlatformCorePerson(defendantId, listOf("RES001"))
    HmctsCourtScheduleApiExtension.hmctsCourtScheduleApi.stubCourtSchedule()

    sendSubscriptionNotificationWaitForRecordToBeCreated(masterDefendantId)

    val file = courtDocumentRepository.findFirstByMasterDefendantIdOrderByIngestionAtDesc(masterDefendantId)!!
    assertThat(file.prisonerNumber).isEqualTo("RES001")
    assertThat(file.matchOutcome).isEqualTo(MatchOutcome.MATCHED_ON_DEFENDANT_ID)

    val stored = courtCaseDefendantRepository.findAllByMasterDefendantIdAndCaseReference(masterDefendantId, CASE_REFERENCE)
    assertThat(stored.first().defendantId).isEqualTo(defendantId)
  }

  @Test
  fun `falls back to the master id when no defendant resolves`() {
    val masterDefendantId = UUID.randomUUID()
    // defendant api returns no defendants (default stub)
    CorePersonApiExtension.corePersonApi.stubCommonPlatformCorePerson(masterDefendantId, listOf("RES002"))

    sendSubscriptionNotificationWaitForRecordToBeCreated(masterDefendantId)

    val file = courtDocumentRepository.findFirstByMasterDefendantIdOrderByIngestionAtDesc(masterDefendantId)!!
    assertThat(file.prisonerNumber).isEqualTo("RES002")
    assertThat(file.matchOutcome).isEqualTo(MatchOutcome.MATCHED_ON_MASTER_DEFENDANT_ID)
  }

  @Test
  fun `uses the store and does not call HMCTS when the master and case are already known`() {
    val masterDefendantId = UUID.randomUUID()
    val defendantId = UUID.randomUUID()
    courtCaseDefendantService.upsert(defendantId, CASE_REFERENCE, masterDefendantId, "Some One", dob)
    CorePersonApiExtension.corePersonApi.stubCommonPlatformCorePerson(defendantId, listOf("RES003"))

    sendSubscriptionNotificationWaitForRecordToBeCreated(masterDefendantId)

    val file = courtDocumentRepository.findFirstByMasterDefendantIdOrderByIngestionAtDesc(masterDefendantId)!!
    assertThat(file.matchOutcome).isEqualTo(MatchOutcome.MATCHED_ON_DEFENDANT_ID)

    HmctsCourtDefendantApiExtension.hmctsCourtDefendantApi.verify(
      0,
      getRequestedFor(urlPathMatching("/defendants/cases/.*")),
    )
  }

  // TODO (CDIA-613): This test reproduces the main issue, but is designed to pass the test
  // TODO (CDIA-613): Update test to reflect the desired situation as stated on the ticket. Expect to fail until fix is implemented
  @Test
  fun `fails to ingest document when case reference has special characters rejected defendants get by Case Reference endpoint`() {
    val masterDefendantId = UUID.randomUUID()
    val defendantId = UUID.randomUUID()
    val testCaseReference = "$CASE_REFERENCE*"
    val encodedCaseReference = UriUtils.encode(testCaseReference, Charsets.UTF_8)

    HmctsCourtDefendantApiExtension.hmctsCourtDefendantApi.stubDefendantsBadRequestError(encodedCaseReference)
    CorePersonApiExtension.corePersonApi.stubCommonPlatformCorePerson(defendantId, listOf("RES001"))
    HmctsCourtScheduleApiExtension.hmctsCourtScheduleApi.stubCourtSchedule(caseReference = testCaseReference)

    sendSubscriptionNotification(masterDefendantId, hmctsCases = listOf(HmctsCase(testCaseReference)))

    await untilAsserted {
      HmctsCourtDefendantApiExtension.hmctsCourtDefendantApi.verify(
        3,
        getRequestedFor(urlPathMatching("/defendants/cases/$encodedCaseReference")),
      )
    }
    await untilCallTo {
      courtDataIngestionQueue.sqsDlqClient!!.countMessagesOnQueue(courtDataIngestionQueue.dlqUrl!!).get()
    } matches { it == 1 }
    assertThat(courtDocumentRepository.countByMasterDefendantId(masterDefendantId)).isEqualTo(0)
  }
}
