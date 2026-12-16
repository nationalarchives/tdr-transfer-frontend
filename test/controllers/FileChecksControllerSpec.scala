package controllers

import cats.implicits.catsSyntaxOptionId
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock
import com.github.tomakehurst.wiremock.client.WireMock._
import configuration.{ApplicationConfig, GraphQLConfiguration, KeycloakConfiguration}
import graphql.codegen.GetConsignmentStatus.getConsignmentStatus.GetConsignment.ConsignmentStatuses
import io.circe.generic.auto._
import io.circe.syntax._
import io.circe.{Json, Printer}
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.when
import org.pac4j.play.scala.SecurityComponents
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures.convertScalaFuture
import org.scalatest.prop.{TableDrivenPropertyChecks, TableFor1}
import play.api.test.CSRFTokenHelper.CSRFRequest
import play.api.test.FakeRequest
import play.api.test.Helpers.{status, status => playStatus, _}
import services.Statuses.{CompletedValue, CompletedWithIssuesValue, UploadType}
import services.MessagingService.UploadFailedEvent
import services._
import testUtils.{CheckPageForStaticElements, FrontEndTestHelper}

import java.util.UUID
import scala.collection.immutable.TreeMap
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.ListHasAsScala

class FileChecksControllerSpec extends FrontEndTestHelper with TableDrivenPropertyChecks with BeforeAndAfterAll {
  implicit val ec: ExecutionContext = ExecutionContext.global

  val totalFiles: Int = 40
  val consignmentId: UUID = UUID.fromString("b5bbe4d6-01a7-4305-99ef-9fce4a67917a")

  val wiremockServer = new WireMockServer(9006)
  val wiremockSfnServer = new WireMockServer(9003)

  override def beforeEach(): Unit = {
    wiremockServer.start()
    wiremockSfnServer.start()
  }

  override def afterEach(): Unit = {
    wiremockServer.resetAll()
    wiremockSfnServer.resetAll()
    wiremockServer.stop()
    wiremockSfnServer.stop()
  }

  override def afterAll(): Unit = {
    wiremockSfnServer.stop()
  }

  val fileChecks: TableFor1[String] = Table(
    "User type",
    "judgment",
    "standard"
  )

  val checkPageForStaticElements = new CheckPageForStaticElements

  def initialiseFileChecks(
      keycloakConfiguration: KeycloakConfiguration,
      controllerComponents: SecurityComponents = getAuthorisedSecurityComponents,
      backendChecksService: Option[BackendChecksService] = None,
      messagingService: MessagingService = mock[MessagingService]
  ): FileChecksController = {

    val graphQLConfiguration = new GraphQLConfiguration(app.configuration)
    val consignmentService = new ConsignmentService(graphQLConfiguration)
    val consignmentStatusService = new ConsignmentStatusService(graphQLConfiguration)
    val applicationConfig = new ApplicationConfig(app.configuration)
    val stepFunction = new StepFunction(applicationConfig)
    val backendChecks = new BackendChecksService(applicationConfig, stepFunction)
    val confirmTransferService = new ConfirmTransferService(graphQLConfiguration)
    val consignmentExportService = new ConsignmentExportService(stepFunction, applicationConfig, graphQLConfiguration)

    new FileChecksController(
      controllerComponents,
      graphQLConfiguration,
      keycloakConfiguration,
      consignmentService,
      frontEndInfoConfiguration,
      backendChecksService.getOrElse(backendChecks),
      consignmentStatusService,
      confirmTransferService,
      consignmentExportService,
      messagingService
    )
  }

  forAll(fileChecks) { userType =>
    "FileChecksController GET" should {
      val (pathName, keycloakConfiguration, expectedTitle, expectedHeading, expectedInstruction, expectedForm) = if (userType == "judgment") {
        (
          "judgment",
          getValidJudgmentUserKeycloakConfiguration,
          "<title>Checking your document - Transfer Digital Records - GOV.UK</title>",
          """<h1 class="govuk-heading-l">Checking your document""",
          """            <p class="govuk-body">The following checks are now being performed:</p>
            |            <ul class="govuk-list govuk-list--bullet">
            |                <li>Document file format</li>
            |                <li>Anti-virus scanning</li>
            |                <li>Validating file integrity</li>
            |            </ul>
            |            <p class="govuk-body">This may take a few minutes. If your document has an unusually large number of pages or images it may take longer.</p>
            |            <p class="govuk-body">Once your document has been checked, you will be redirected automatically.</p>""".stripMargin,
          s"""<form action="/judgment/$consignmentId/file-checks-results" method="GET" id="file-checks-form">""".stripMargin
        )
      } else {
        (
          "consignment",
          getValidStandardUserKeycloakConfiguration,
          "<title>Checking your records - Transfer Digital Records - GOV.UK</title>",
          """<h1 class="govuk-heading-l">Checking your records</h1>""",
          """            <p class="govuk-body">Please wait while your records are being checked. This may take a few minutes.</p>
            |            <p class="govuk-body">The following checks are now being performed:</p>
            |            <ul class="govuk-list govuk-list--bullet">
            |                <li>Anti-virus scanning</li>
            |                <li>Identifying file formats</li>
            |                <li>Validating data integrity</li>
            |            </ul>""".stripMargin,
          s"""<input id="fileChecksResultsUrl" type="hidden" value="/consignment/$consignmentId/file-checks-results">"""
        )
      }

      s"render the $userType fileChecks page if the checks are incomplete" in {
        val filesProcessedWithAntivirus = 6

        val filesProcessedWithChecksum = 12
        val filesProcessedWithFFID = 8
        val dataString: String = progressData(filesProcessedWithAntivirus, filesProcessedWithChecksum, filesProcessedWithFFID, allChecksSucceeded = false)
        val uploadStatus = List(ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), UploadType.id, CompletedValue.value, someDateTime, None))
        setConsignmentReferenceResponse(wiremockServer)
        setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = uploadStatus)
        mockGetFileCheckProgress(dataString, userType)
        val fileChecksController = initialiseFileChecks(keycloakConfiguration)

        val uploadFailed = "false"
        val fileChecksPage = if (userType == "judgment") {
          fileChecksController
            .judgmentFileChecksPage(consignmentId, Some(uploadFailed))
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=$uploadFailed").withCSRFToken)
        } else {
          fileChecksController
            .fileChecksPage(consignmentId, Some(uploadFailed))
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=$uploadFailed").withCSRFToken)
        }

        val fileChecksPageAsString = contentAsString(fileChecksPage)

        playStatus(fileChecksPage) mustBe OK
        contentType(fileChecksPage) mustBe Some("text/html")
        headers(fileChecksPage) mustBe TreeMap("Cache-Control" -> "no-store, must-revalidate")

        checkPageForStaticElements.checkContentOfPagesThatUseMainScala(fileChecksPageAsString, userType = userType)
        fileChecksPageAsString must include(expectedTitle)
        fileChecksPageAsString must include(expectedHeading)
        fileChecksPageAsString must include(expectedInstruction)
        // The poller needs both the class that starts it and a csrfToken to call the endpoint.
        fileChecksPageAsString must include("file-check-progress")
        fileChecksPageAsString must include("""name="csrfToken"""")
        if (userType == "judgment") {
          fileChecksPageAsString must include("""<input id="consignmentId" type="hidden" value="b5bbe4d6-01a7-4305-99ef-9fce4a67917a">""")
          fileChecksPageAsString must include(expectedForm)
        } else {
          fileChecksPageAsString must not include """id="file-checks-form""""
          fileChecksPageAsString must include(
            """            <p class="govuk-body govuk-!-margin-bottom-7">For more information on these checks, please see our
              |                <a href="/faq#progress-checks" target="_blank" rel="noopener noreferrer" class="govuk-link">FAQ (opens in new tab)</a> for this service.
              |            </p>""".stripMargin
          )
          fileChecksPageAsString must include(expectedForm)
        }
      }

      s"return a redirect to the auth server with an unauthenticated $userType user" in {
        val controller = initialiseFileChecks(keycloakConfiguration, getUnauthorisedSecurityComponents)
        val fileChecksPage = controller.fileChecksPage(consignmentId, None).apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks"))

        playStatus(fileChecksPage) mustBe FOUND
        redirectLocation(fileChecksPage).get must startWith("/auth/realms/tdr/protocol/openid-connect/auth")
      }

      s"render the $userType file checks complete page if the file checks are complete and all checks are successful" in {
        val backendChecksService = mock[BackendChecksService]
        val dataString: String = progressData(filesProcessedWithAntivirus = 40, filesProcessedWithChecksum = 40, filesProcessedWithFFID = 40, allChecksSucceeded = true)

        // A judgment user only sees this page once the export has been triggered.
        val exportStatus =
          if (userType == "judgment") List(ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), "Export", InProgress.value, someDateTime, None)) else Nil
        val uploadStatus = ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), UploadType.id, InProgress.value, someDateTime, None) :: exportStatus
        when(backendChecksService.triggerBackendChecks(org.mockito.ArgumentMatchers.eq(consignmentId), anyString())).thenReturn(Future.successful(true))
        mockGetFileCheckProgress(dataString, userType)
        setUpdateConsignmentStatus(wiremockServer)
        setConsignmentReferenceResponse(wiremockServer)
        setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = uploadStatus)

        val fileChecksController = initialiseFileChecks(keycloakConfiguration, backendChecksService = backendChecksService.some)

        val uploadFailed = "false"
        val fileChecksPage = if (userType == "judgment") {
          fileChecksController
            .judgmentFileChecksPage(consignmentId, Some(uploadFailed))
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=$uploadFailed").withCSRFToken)
        } else {
          fileChecksController
            .fileChecksPage(consignmentId, Some(uploadFailed))
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=$uploadFailed").withCSRFToken)
        }

        val fileChecksCompletePageAsString = contentAsString(fileChecksPage)

        playStatus(fileChecksPage) mustBe OK

        wiremockServer.verify(postRequestedFor(urlEqualTo("/graphql")).withRequestBody(containing("updateConsignmentStatus")))
        checkPageForStaticElements.checkContentOfPagesThatUseMainScala(fileChecksCompletePageAsString, userType = userType)
        fileChecksCompletePageAsString must include(expectedTitle)
        fileChecksCompletePageAsString must include(expectedHeading)
        fileChecksCompletePageAsString must include("Your upload and checks have been completed.")
        // Checks are done and no csrfToken is rendered, so the poller must not start here.
        fileChecksCompletePageAsString must not include "file-check-progress"
        fileChecksCompletePageAsString must not include (
          s"""                <a role="button" data-prevent-double-click="true" class="govuk-button" data-module="govuk-button"
                                                                                 href="/$pathName/$consignmentId/file-checks">
        Continue"""
        )
      }

      if (userType == "judgment") {
        "render the judgment fileChecks page if the checks are successful but the export has not been triggered" in {
          val dataString: String = progressData(40, 40, 40, allChecksSucceeded = true)
          val uploadStatus = List(ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), UploadType.id, CompletedValue.value, someDateTime, None))

          mockGetFileCheckProgress(dataString, userType)
          setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = uploadStatus)
          setConsignmentReferenceResponse(wiremockServer)

          val fileChecksPage = initialiseFileChecks(keycloakConfiguration)
            .judgmentFileChecksPage(consignmentId, None)
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks").withCSRFToken)
          val fileChecksPageAsString = contentAsString(fileChecksPage)

          playStatus(fileChecksPage) mustBe OK
          // The progress page's script continues the transfer, which triggers the export.
          fileChecksPageAsString must include("file-check-progress")
          fileChecksPageAsString must include("""name="csrfToken"""")
          fileChecksPageAsString must include(expectedForm)
          fileChecksPageAsString must not include "Your upload and checks have been completed."
        }
      }

      s"render the $userType file checks complete page if the file checks are complete and all checks are not successful" in {
        val dataString: String = progressData(40, 40, 40, allChecksSucceeded = false)
        val uploadStatus = List(ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), UploadType.id, CompletedValue.value, someDateTime, None))

        mockGetFileCheckProgress(dataString, userType)
        setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = uploadStatus)
        setConsignmentReferenceResponse(wiremockServer)

        val controller = initialiseFileChecks(keycloakConfiguration)

        val fileChecksCompletePage = if (userType == "judgment") {
          controller.judgmentFileChecksPage(consignmentId, None).apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks"))
        } else {
          controller.fileChecksPage(consignmentId, None).apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks"))
        }
        val fileChecksCompletePageAsString = contentAsString(fileChecksCompletePage)

        checkPageForStaticElements.checkContentOfPagesThatUseMainScala(fileChecksCompletePageAsString, userType = userType)
        playStatus(fileChecksCompletePage) mustBe OK
        fileChecksCompletePageAsString must include(expectedTitle)
        fileChecksCompletePageAsString must include(expectedHeading)
        fileChecksCompletePageAsString must include("Your upload and checks have been completed.")
        fileChecksCompletePageAsString must not include (
          s"""                <a role="button" data-prevent-double-click="true" class="govuk-button" data-module="govuk-button"
                                                                                 href="/$pathName/$consignmentId/file-checks">
        Continue"""
        )
      }

      s"render the $userType error page if the user upload fails and ensure consignment status is updated" in {
        val filesProcessedWithAntivirus = 6
        val filesProcessedWithChecksum = 12
        val filesProcessedWithFFID = 8
        val dataString: String = progressData(filesProcessedWithAntivirus, filesProcessedWithChecksum, filesProcessedWithFFID, allChecksSucceeded = false)

        val uploadStatus = List(ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), UploadType.id, CompletedValue.value, someDateTime, None))
        mockGetFileCheckProgress(dataString, userType)
        setUpdateConsignmentStatus(wiremockServer)
        setConsignmentReferenceResponse(wiremockServer)
        setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = uploadStatus)

        setConsignmentSummaryResponse(wiremockServer, seriesName = Some("MOCK1"), transferringBodyName = Some("Mock Body"))
        val messagingService = mock[MessagingService]
        val fileChecksController = initialiseFileChecks(keycloakConfiguration, messagingService = messagingService)

        val uploadFailed = "true"
        val error = Some("TimeoutError:\nRequest timed out")
        val fileChecksPage = if (userType == "judgment") {
          fileChecksController
            .judgmentFileChecksPage(consignmentId, Some(uploadFailed), error)
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=$uploadFailed").withCSRFToken)
        } else {
          fileChecksController
            .fileChecksPage(consignmentId, Some(uploadFailed), error)
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=$uploadFailed").withCSRFToken)
        }

        val fileChecksPageAsString = contentAsString(fileChecksPage)

        playStatus(fileChecksPage) mustBe OK
        contentType(fileChecksPage) mustBe Some("text/html")
        headers(fileChecksPage) mustBe TreeMap("Cache-Control" -> "no-store, must-revalidate")

        checkPageForStaticElements.checkContentOfPagesThatUseMainScala(fileChecksPageAsString, userType = userType)

        fileChecksPageAsString must include(
          """<h2 class="govuk-error-summary__title" id="error-summary-title">
            |              There is a problem
            |            </h2>""".stripMargin
        )
        fileChecksPageAsString must include("""<p>Your upload was interrupted and could not be completed.</p>""")
        wiremockServer.verify(postRequestedFor(urlEqualTo("/graphql")).withRequestBody(containing("updateConsignmentStatus")))
        org.mockito.Mockito
          .verify(messagingService)
          .sendUploadFailedNotification(
            UploadFailedEvent(
              environment = "mockStage",
              consignmentReference = "TEST-TDR-2021-GB",
              consignmentId = consignmentId.toString,
              transferringBodyName = Some("Mock Body"),
              seriesName = Some("MOCK1"),
              userId = "c140d49c-93d0-4345-8d71-c97ff28b947e",
              errorMessage = Some("TimeoutError: Request timed out")
            )
          )
      }

      s"send an upload failed notification without an error message for a $userType user if no error is provided" in {
        mockGetFileCheckProgress(progressData(6, 12, 8, allChecksSucceeded = false), userType)
        val uploadStatus = List(ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), UploadType.id, CompletedValue.value, someDateTime, None))
        setUpdateConsignmentStatus(wiremockServer)
        setConsignmentReferenceResponse(wiremockServer)
        setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = uploadStatus)

        val messagingService = mock[MessagingService]
        val fileChecksController = initialiseFileChecks(keycloakConfiguration, messagingService = messagingService)

        val fileChecksPage = if (userType == "judgment") {
          fileChecksController
            .judgmentFileChecksPage(consignmentId, Some("true"))
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=true").withCSRFToken)
        } else {
          fileChecksController
            .fileChecksPage(consignmentId, Some("true"))
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=true").withCSRFToken)
        }

        playStatus(fileChecksPage) mustBe OK
        val captor = org.mockito.ArgumentCaptor.forClass(classOf[UploadFailedEvent])
        org.mockito.Mockito.verify(messagingService).sendUploadFailedNotification(captor.capture())
        captor.getValue.errorMessage mustBe None
        captor.getValue.seriesName mustBe None
        captor.getValue.transferringBodyName mustBe None
      }

      s"render the $userType error page if the user upload succeeds but backendChecks fails to trigger" in {
        val backendChecksService = mock[BackendChecksService]
        val filesProcessedWithAntivirus = 6

        val filesProcessedWithChecksum = 12
        val filesProcessedWithFFID = 8
        val dataString: String = progressData(filesProcessedWithAntivirus, filesProcessedWithChecksum, filesProcessedWithFFID, allChecksSucceeded = false)

        val uploadStatus = List(ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), UploadType.id, InProgress.value, someDateTime, None))
        when(backendChecksService.triggerBackendChecks(org.mockito.ArgumentMatchers.any(classOf[UUID]), anyString)).thenReturn(Future.successful(false))
        mockGetFileCheckProgress(dataString, userType)
        setUpdateConsignmentStatus(wiremockServer)
        setConsignmentReferenceResponse(wiremockServer)
        setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = uploadStatus)

        val fileChecksController = initialiseFileChecks(keycloakConfiguration, backendChecksService = backendChecksService.some)

        val uploadFailed = "false"
        val fileChecksPage = if (userType == "judgment") {
          fileChecksController
            .judgmentFileChecksPage(consignmentId, Some(uploadFailed))
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=$uploadFailed").withCSRFToken)
        } else {
          fileChecksController
            .fileChecksPage(consignmentId, Some(uploadFailed))
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=$uploadFailed").withCSRFToken)
        }

        val fileChecksPageAsString = contentAsString(fileChecksPage)

        playStatus(fileChecksPage) mustBe OK
        contentType(fileChecksPage) mustBe Some("text/html")
        headers(fileChecksPage) mustBe TreeMap("Cache-Control" -> "no-store, must-revalidate")

        checkPageForStaticElements.checkContentOfPagesThatUseMainScala(fileChecksPageAsString, userType = userType)

        fileChecksPageAsString must include(
          """<h2 class="govuk-error-summary__title" id="error-summary-title">
            |              There is a problem
            |            </h2>""".stripMargin
        )
        fileChecksPageAsString must include("""<p>Your upload was interrupted and could not be completed.</p>""")
        wiremockServer.verify(postRequestedFor(urlEqualTo("/graphql")).withRequestBody(containing("updateConsignmentStatus")))
      }

      s"render the $userType error page if the user upload status is 'CompletedWithIssues'" in {
        val backendChecksService = mock[BackendChecksService]
        val filesProcessedWithAntivirus = 6

        val filesProcessedWithChecksum = 12
        val filesProcessedWithFFID = 8
        val dataString: String = progressData(filesProcessedWithAntivirus, filesProcessedWithChecksum, filesProcessedWithFFID, allChecksSucceeded = false)

        val uploadStatus = List(ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), UploadType.id, CompletedWithIssuesValue.value, someDateTime, None))
        when(backendChecksService.triggerBackendChecks(org.mockito.ArgumentMatchers.any(classOf[UUID]), anyString)).thenReturn(Future.successful(false))
        mockGetFileCheckProgress(dataString, userType)
        setUpdateConsignmentStatus(wiremockServer)
        setConsignmentReferenceResponse(wiremockServer)
        setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = uploadStatus)

        val fileChecksController = initialiseFileChecks(keycloakConfiguration)

        val uploadFailed = "false"
        val fileChecksPage = if (userType == "judgment") {
          fileChecksController
            .judgmentFileChecksPage(consignmentId, Some(uploadFailed))
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=$uploadFailed").withCSRFToken)
        } else {
          fileChecksController
            .fileChecksPage(consignmentId, Some(uploadFailed))
            .apply(FakeRequest(GET, s"/$pathName/$consignmentId/file-checks?uploadFailed=$uploadFailed").withCSRFToken)
        }

        val fileChecksPageAsString = contentAsString(fileChecksPage)

        playStatus(fileChecksPage) mustBe OK
        contentType(fileChecksPage) mustBe Some("text/html")
        headers(fileChecksPage) mustBe TreeMap("Cache-Control" -> "no-store, must-revalidate")

        checkPageForStaticElements.checkContentOfPagesThatUseMainScala(fileChecksPageAsString, userType = userType)

        fileChecksPageAsString must include(
          """<h2 class="govuk-error-summary__title" id="error-summary-title">
            |              There is a problem
            |            </h2>""".stripMargin
        )
        fileChecksPageAsString must include("""<p>Your upload was interrupted and could not be completed.</p>""")
        wiremockServer.verify(0, postRequestedFor(urlEqualTo("/graphql")).withRequestBody(containing("updateConsignmentStatus")))
        wiremockServer.verify(0, postRequestedFor(urlEqualTo("/graphql")).withRequestBody(containing("getFileCheckProgress")))
      }
    }
  }

  "FileChecksController fileCheckProgress" should {
    "call the fileCheckProgress endpoint" in {
      val controller = initialiseFileChecks(getValidStandardUserKeycloakConfiguration)

      mockGetFileCheckProgress(progressData(1, 1, 1, allChecksSucceeded = true), "standard")

      val fileChecksResults = controller
        .fileCheckProgress(consignmentId)
        .apply(FakeRequest(POST, s"/consignment/$consignmentId/file-check-progress").withCSRFToken)

      playStatus(fileChecksResults) mustBe OK

      val body = contentAsString(fileChecksResults)
      body must include("\"backendChecksFailed\":false")

      wiremockServer.getAllServeEvents.asScala.nonEmpty must be(true)
    }

    "use the summary query so that a file status row is not fetched for every file" in {
      val controller = initialiseFileChecks(getValidStandardUserKeycloakConfiguration)

      mockGetFileCheckProgress(progressData(1, 1, 1, allChecksSucceeded = true), "standard")

      val fileChecksResults = controller
        .fileCheckProgress(consignmentId)
        .apply(FakeRequest(POST, s"/consignment/$consignmentId/file-check-progress").withCSRFToken)

      playStatus(fileChecksResults) mustBe OK

      wiremockServer.verify(postRequestedFor(urlEqualTo("/graphql")).withRequestBody(containing("getFileCheckProgressSummary")))
      wiremockServer.verify(0, postRequestedFor(urlEqualTo("/graphql")).withRequestBody(containing("fileStatuses")))
    }

    "return backendChecksFailed=true when ClientChecks Failed and ServerFFID InProgress" in {
      val controller = initialiseFileChecks(getValidStandardUserKeycloakConfiguration)

      mockGetFileCheckProgress(
        progressData(
          1,
          1,
          1,
          allChecksSucceeded = false,
          consignmentStatuses = List(
            ("ClientChecks", "Failed"),
            ("ServerFFID", "InProgress")
          )
        ),
        "standard"
      )

      val fileChecksResults = controller
        .fileCheckProgress(consignmentId)
        .apply(FakeRequest(POST, s"/consignment/$consignmentId/file-check-progress").withCSRFToken)

      playStatus(fileChecksResults) mustBe OK
      contentAsString(fileChecksResults) must include("\"backendChecksFailed\":true")
    }

    "return a retryable error if the API returns an error" in {
      val controller = initialiseFileChecks(getValidStandardUserKeycloakConfiguration)

      wiremockServer.stubFor(
        post(urlEqualTo("/graphql"))
          .withRequestBody(containing("getFileCheckProgress"))
          .willReturn(serverError())
      )

      val fileChecksResponse = controller
        .fileCheckProgress(consignmentId)
        .apply(FakeRequest(POST, s"/consignment/$consignmentId/file-check-progress").withCSRFToken)

      // The poller retries on a non-200, so a failed read must not bring down the request and
      // leave the file checks page unable to progress.
      playStatus(fileChecksResponse) mustBe SERVICE_UNAVAILABLE
      contentAsString(fileChecksResponse) must include("Could not retrieve file check progress")
    }

    "not return the per file data the progress poller does not use" in {
      val controller = initialiseFileChecks(getValidStandardUserKeycloakConfiguration)

      mockGetFileCheckProgress(progressData(1, 1, 1, allChecksSucceeded = true), "standard")

      val fileChecksResults = controller
        .fileCheckProgress(consignmentId)
        .apply(FakeRequest(POST, s"/consignment/$consignmentId/file-check-progress").withCSRFToken)

      playStatus(fileChecksResults) mustBe OK
      contentAsString(fileChecksResults) must not include "\"files\""
    }
  }

  "FileChecksController transferProgress" should {
    "return in progress when file checks are still in progress" in {
      val controller = initialiseFileChecks(getValidJudgmentUserKeycloakConfiguration)

      mockGetFileCheckProgress(progressData(1, 1, 1, allChecksSucceeded = false), "judgment")

      val results = controller
        .transferProgress(consignmentId)
        .apply(FakeRequest(POST, s"/judgment/$consignmentId/transfer-progress").withCSRFToken)

      playStatus(results) mustBe OK

      val transferProgressAsString = contentAsString(results)
      transferProgressAsString must be("{\"fileChecksStatus\":\"InProgress\",\"exportStatus\":\"\"}")
    }

    "return CompletedWithIssues when file checks failed" in {
      val controller = initialiseFileChecks(getValidJudgmentUserKeycloakConfiguration)

      mockGetFileCheckProgress(progressData(40, 40, 40, allChecksSucceeded = false), "judgment")

      val results = controller
        .transferProgress(consignmentId)
        .apply(FakeRequest(POST, s"/judgment/$consignmentId/transfer-progress").withCSRFToken)

      playStatus(results) mustBe OK

      val transferProgressAsString = contentAsString(results)
      transferProgressAsString must be("{\"fileChecksStatus\":\"CompletedWithIssues\",\"exportStatus\":\"\"}")
    }

    val exportTriggerResponses = Table(
      ("description", "step function response", "expected export status"),
      ("the export trigger is confirmed", aResponse().withStatus(200), "InProgress"),
      (
        "the export execution has already finished",
        aResponse().withStatus(400).withBody("""{"__type":"com.amazonaws.swf.service.v2.model#ExecutionAlreadyExists","message":"Execution Already Exists"}"""),
        "InProgress"
      ),
      ("the export trigger fails", aResponse().withStatus(500), "")
    )

    forAll(exportTriggerResponses) { (description, sfnResponse, expectedExportStatus) =>
      s"return export status '$expectedExportStatus' when file checks succeeded, export is InProgress and $description" in {
        val controller = initialiseFileChecks(getValidJudgmentUserKeycloakConfiguration)

        mockGetFileCheckProgress(progressData(40, 40, 40, allChecksSucceeded = true), "judgment")
        setConsignmentReferenceResponse(wiremockServer)
        val consignmentStatuses = List(
          ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), "Export", "InProgress", someDateTime, None)
        )
        setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = consignmentStatuses)
        wiremockSfnServer.stubFor(post(anyUrl()).willReturn(sfnResponse))

        val results = controller
          .transferProgress(consignmentId)
          .apply(FakeRequest(POST, s"/judgment/$consignmentId/transfer-progress").withCSRFToken)

        playStatus(results) mustBe OK
        contentAsString(results) must be(s"""{"fileChecksStatus":"Completed","exportStatus":"$expectedExportStatus"}""")
        wiremockSfnServer.verify(
          moreThanOrExactly(1),
          postRequestedFor(anyUrl()).withRequestBody(containing(""""name":"TEST-TDR-2021-GB-export""""))
        )
      }
    }

    "return Completed with export status Completed without re-triggering the export" in {
      val controller = initialiseFileChecks(getValidJudgmentUserKeycloakConfiguration)

      mockGetFileCheckProgress(progressData(40, 40, 40, allChecksSucceeded = true), "judgment")
      val consignmentStatuses = List(
        ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), "Export", "Completed", someDateTime, None)
      )
      setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = consignmentStatuses)

      val results = controller
        .transferProgress(consignmentId)
        .apply(FakeRequest(POST, s"/judgment/$consignmentId/transfer-progress").withCSRFToken)

      playStatus(results) mustBe OK
      contentAsString(results) must be("""{"fileChecksStatus":"Completed","exportStatus":"Completed"}""")
      wiremockSfnServer.verify(0, postRequestedFor(anyUrl()))
    }

    "return 403 if the consignment is not a judgment" in {
      val controller = initialiseFileChecks(getValidJudgmentUserKeycloakConfiguration)
      setConsignmentTypeResponse(wiremockServer, "standard")

      val results = controller
        .transferProgress(consignmentId)
        .apply(FakeRequest(POST, s"/judgment/$consignmentId/transfer-progress").withCSRFToken)

      playStatus(results) mustBe FORBIDDEN
    }

    "return 403 if the user is not a judgment user" in {
      val controller = initialiseFileChecks(getValidStandardUserKeycloakConfiguration)
      setConsignmentTypeResponse(wiremockServer, "judgment")

      val results = controller
        .transferProgress(consignmentId)
        .apply(FakeRequest(POST, s"/judgment/$consignmentId/transfer-progress").withCSRFToken)

      playStatus(results) mustBe FORBIDDEN
    }

    "throw an error if the API returns an error" in {
      val controller = initialiseFileChecks(getValidJudgmentUserKeycloakConfiguration)

      wiremockServer.stubFor(
        post(urlEqualTo("/graphql"))
          .withRequestBody(containing("getFileCheckProgress"))
          .willReturn(serverError())
      )

      val transferProgressResponse = controller
        .transferProgress(consignmentId)
        .apply(FakeRequest(POST, s"/judgment/$consignmentId/transfer-progress").withCSRFToken)

      val exception: Throwable = transferProgressResponse.failed.futureValue
      exception.getMessage must startWith("Unexpected response from GraphQL API")
    }
  }

  "FileChecksController judgmentCompleteTransfer" should {

    s"return a redirect to the auth server if an unauthenticated user tries to access the judgment complete transfer page" in {
      val fileChecksController = initialiseFileChecks(getValidJudgmentUserKeycloakConfiguration, getUnauthorisedSecurityComponents)
      val recordChecksResultsPage = fileChecksController
        .judgmentCompleteTransfer(consignmentId)
        .apply(FakeRequest(GET, s"/judgment/$consignmentId/continue-transfer"))

      status(recordChecksResultsPage) mustBe FOUND
      redirectLocation(recordChecksResultsPage).get must startWith("/auth/realms/tdr/protocol/openid-connect/auth")
    }

    s"return 'FileChecksFailed' if some file checks have failed" in {

      setConsignmentReferenceResponse(wiremockServer)
      setConsignmentStatusResponse(app.configuration, wiremockServer)
      val dataString: String = progressData(filesProcessedWithAntivirus = 40, filesProcessedWithChecksum = 40, filesProcessedWithFFID = 40, allChecksSucceeded = false)
      mockGetFileCheckProgress(dataString, "judgment")

      val fileChecksController = initialiseFileChecks(getValidJudgmentUserKeycloakConfiguration)
      val recordCheckResultsPage = fileChecksController.judgmentCompleteTransfer(consignmentId).apply(FakeRequest(GET, s"/judgment/$consignmentId/continue-transfer"))
      status(recordCheckResultsPage) mustBe OK
      contentAsString(recordCheckResultsPage) mustBe "FileChecksFailed"
    }

    s"return 'TransferAlreadyCompleted' if the export is already in progress" in {
      val consignmentStatuses = List(
        ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), "Export", "InProgress", someDateTime, None)
      )
      setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = consignmentStatuses)
      setConsignmentReferenceResponse(wiremockServer)
      val dataString: String = progressData(filesProcessedWithAntivirus = 40, filesProcessedWithChecksum = 40, filesProcessedWithFFID = 40, allChecksSucceeded = false)
      mockGetFileCheckProgress(dataString, "judgment")

      val fileChecksController = initialiseFileChecks(getValidJudgmentUserKeycloakConfiguration)
      val recordCheckResultsPage = fileChecksController.judgmentCompleteTransfer(consignmentId).apply(FakeRequest(GET, s"/judgment/$consignmentId/continue-transfer"))
      status(recordCheckResultsPage) mustBe OK
      contentAsString(recordCheckResultsPage) mustBe "TransferAlreadyCompleted"
    }

    s"return 'Completed' if the file checks are succeeded and export is triggered" in {
      setConsignmentStatusResponse(app.configuration, wiremockServer)
      setConsignmentReferenceResponse(wiremockServer)
      stubFinalTransferConfirmationResponseWithServer(wiremockServer, consignmentId)
      stubUpdateTransferInitiatedResponse(wiremockServer, consignmentId)

      wiremockSfnServer.stubFor(
        post(anyUrl())
          .withRequestBody(containing("stateMachineArn"))
          .willReturn(aResponse().withStatus(200))
      )

      val dataString: String = progressData(filesProcessedWithAntivirus = 40, filesProcessedWithChecksum = 40, filesProcessedWithFFID = 40, allChecksSucceeded = true)
      mockGetFileCheckProgress(dataString, "judgment")

      val fileChecksController = initialiseFileChecks(getValidJudgmentUserKeycloakConfiguration)
      val recordCheckResultsPage = fileChecksController.judgmentCompleteTransfer(consignmentId).apply(FakeRequest(GET, s"/judgment/$consignmentId/continue-transfer"))
      status(recordCheckResultsPage) mustBe OK
      contentAsString(recordCheckResultsPage) mustBe "Completed"
      wiremockSfnServer.verify(
        WireMock.exactly(1),
        postRequestedFor(anyUrl()).withRequestBody(containing(""""name":"TEST-TDR-2021-GB-export""""))
      )
    }

    "render an error when export status is unknown value" in {
      val fileCheckResultsController = initialiseFileChecks(getValidJudgmentUserKeycloakConfiguration)

      val consignmentStatuses = List(ConsignmentStatuses(UUID.randomUUID(), UUID.randomUUID(), "Export", "aaaa", someDateTime, None))
      setConsignmentStatusResponse(app.configuration, wiremockServer, consignmentStatuses = consignmentStatuses)
      setConsignmentTypeResponse(wiremockServer, "judgment")
      setConsignmentReferenceResponse(wiremockServer)

      val recordCheckResultsPage = fileCheckResultsController
        .judgmentCompleteTransfer(consignmentId)
        .apply(FakeRequest(GET, s"/consignment/$consignmentId/continue-transfer").withCSRFToken)

      val failure: Throwable = recordCheckResultsPage.failed.futureValue
      failure mustBe an[Exception]
    }
  }

  private def mockGetFileCheckProgress(dataString: String, userType: String) = {
    setConsignmentTypeResponse(wiremockServer, userType)
    wiremockServer.stubFor(
      post(urlEqualTo("/graphql"))
        .withRequestBody(containing("getFileCheckProgress"))
        .willReturn(okJson(dataString))
    )
  }

  forAll(userChecks) { (user, url) =>
    s"The $url upload page" should {
      s"return 403 if the url doesn't match the consignment type" in {
        val controller = initialiseFileChecks(getValidStandardUserKeycloakConfiguration)

        val fileChecksPage = url match {
          case "judgment" =>
            setConsignmentTypeResponse(wiremockServer, "standard")
            controller
              .judgmentFileChecksPage(consignmentId, None)
              .apply(FakeRequest(GET, s"/judgment/$consignmentId/file-checks"))
          case "consignment" =>
            setConsignmentTypeResponse(wiremockServer, "judgment")
            controller
              .fileChecksPage(consignmentId, None)
              .apply(FakeRequest(GET, s"/consignment/$consignmentId/file-checks"))
        }
        playStatus(fileChecksPage) mustBe FORBIDDEN
      }
    }
  }

  "return forbidden for a TNA user" in {
    val controller = initialiseFileChecks(getValidTNAUserKeycloakConfiguration())
    setConsignmentTypeResponse(wiremockServer, "standard")
    val fileChecksPage = controller
      .fileChecksPage(consignmentId, None)
      .apply(FakeRequest(GET, s"/judgment/$consignmentId/file-checks"))
    playStatus(fileChecksPage) mustBe FORBIDDEN
  }

  private def progressData(
      filesProcessedWithAntivirus: Int,
      filesProcessedWithChecksum: Int,
      filesProcessedWithFFID: Int,
      allChecksSucceeded: Boolean,
      fileStatusList: List[String] = List("Success"),
      consignmentStatuses: List[(String, String)] = Nil
  ): String = {
    val responseJson = Json.obj(
      "data" -> Json.obj(
        "getConsignment" -> Json.obj(
          "allChecksSucceeded" -> Json.fromBoolean(allChecksSucceeded),
          "parentFolder" -> Json.fromString(""),
          "consignmentReference" -> Json.fromString("TEST-TDR-2021-GB"),
          "totalFiles" -> Json.fromInt(totalFiles),
          "files" -> Json.arr(
            fileStatusList.map(fileStatus =>
              Json.obj(
                "fileStatuses" -> Json.arr(
                  Json.obj(
                    "fileId" -> Json.fromString(UUID.randomUUID().toString),
                    "statusType" -> Json.fromString("FFID"),
                    "statusValue" -> Json.fromString(fileStatus)
                  )
                )
              )
            ): _*
          ),
          "fileChecks" -> Json.obj(
            "antivirusProgress" -> Json.obj("filesProcessed" -> Json.fromInt(filesProcessedWithAntivirus)),
            "checksumProgress" -> Json.obj("filesProcessed" -> Json.fromInt(filesProcessedWithChecksum)),
            "ffidProgress" -> Json.obj("filesProcessed" -> Json.fromInt(filesProcessedWithFFID))
          ),
          "consignmentStatuses" -> Json.arr(consignmentStatuses.map { case (statusType, value) =>
            Json.obj(
              "statusType" -> Json.fromString(statusType),
              "value" -> Json.fromString(value)
            )
          }: _*)
        )
      )
    )

    responseJson.printWith(Printer(dropNullValues = false, ""))
  }
}
