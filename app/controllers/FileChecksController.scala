package controllers

import auth.TokenSecurity
import com.nimbusds.oauth2.sdk.token.BearerAccessToken
import configuration.{ApplicationConfig, GraphQLConfiguration, KeycloakConfiguration}
import graphql.codegen.GetConsignmentStatus.getConsignmentStatus.GetConsignment.ConsignmentStatuses
import graphql.codegen.types.ConsignmentStatusInput
import io.circe.Encoder
import io.circe.generic.semiauto.deriveEncoder
import io.circe.syntax._
import io.circe.Json
import org.pac4j.play.scala.SecurityComponents
import play.api.Logging
import play.api.i18n.I18nSupport
import play.api.mvc._
import services.Statuses._
import services._
import services.MessagingService.UploadFailedEvent
import uk.gov.nationalarchives.tdr.keycloak.Token
import viewsapi.Caching.preventCaching

import java.util.UUID
import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future, blocking}

@Singleton
class FileChecksController @Inject() (
    val controllerComponents: SecurityComponents,
    val graphqlConfiguration: GraphQLConfiguration,
    val keycloakConfiguration: KeycloakConfiguration,
    val consignmentService: ConsignmentService,
    val applicationConfig: ApplicationConfig,
    val backendChecksService: BackendChecksService,
    val consignmentStatusService: ConsignmentStatusService,
    val confirmTransferService: ConfirmTransferService,
    val consignmentExportService: ConsignmentExportService,
    val messagingService: MessagingService
)(implicit val ec: ExecutionContext)
    extends TokenSecurity
    with I18nSupport
    with Logging {

  implicit val jsonEncoder: Encoder[TransferProgress] = deriveEncoder[TransferProgress]

  private def getFileChecksProgress(request: Request[AnyContent], consignmentId: UUID)(implicit requestHeader: RequestHeader): Future[FileChecksProgress] = {
    consignmentService
      .fileCheckProgressSummary(consignmentId, request.token.bearerAccessToken)
      .map { fileCheckProgress =>
        FileChecksProgress(
          fileCheckProgress.allChecksSucceeded,
          fileCheckProgress.totalFiles,
          fileCheckProgress.fileChecks.antivirusProgress.filesProcessed * 100 / fileCheckProgress.totalFiles,
          fileCheckProgress.fileChecks.checksumProgress.filesProcessed * 100 / fileCheckProgress.totalFiles,
          fileCheckProgress.fileChecks.ffidProgress.filesProcessed * 100 / fileCheckProgress.totalFiles
        )
      }
  }

  private val maxUploadErrorLength = 200

  // The error comes from a user controlled query parameter, so it is cleaned and bounded before being sent on.
  private def sanitiseUploadError(error: Option[String]): Option[String] =
    error.map(_.replaceAll("\\p{Cntrl}", " ").trim.take(maxUploadErrorLength)).filter(_.nonEmpty)

  private def handleFailedUpload(consignmentId: UUID, consignmentRef: String, isJudgmentUser: Boolean, token: BearerAccessToken, error: Option[String])(implicit
      request: Request[AnyContent]
  ): Future[Result] = {
    for {
      _ <- consignmentStatusService.updateConsignmentStatus(ConsignmentStatusInput(consignmentId, UploadType.id, Some(CompletedWithIssuesValue.value), None, None), token)
      consignmentDetails <- consignmentService
        .getConsignmentConfirmTransfer(consignmentId, token)
        .map(consignment => (consignment.transferringBodyName, consignment.seriesName))
        .recover { case e: Exception =>
          logger.error(s"Failed to get the transferring body and series for consignment $consignmentId", e)
          (None, None)
        }
      (transferringBodyName, seriesName) = consignmentDetails
    } yield {
      messagingService.sendUploadFailedNotification(
        UploadFailedEvent(
          environment = applicationConfig.frontEndInfo.stage,
          consignmentReference = consignmentRef,
          consignmentId = consignmentId.toString,
          transferringBodyName = transferringBodyName,
          seriesName = seriesName,
          userId = request.token.userId.toString,
          errorMessage = sanitiseUploadError(error)
        )
      )
      Ok(views.html.uploadInProgress(consignmentId, consignmentRef, "Uploading your records", request.token.name, isJudgmentUser))
        .uncache()
    }
  }

  private def triggerBackendChecks(consignmentId: UUID, consignmentRef: String, token: BearerAccessToken): Future[Boolean] = {
    for {
      backendChecksTriggered <- backendChecksService.triggerBackendChecks(consignmentId, consignmentRef)
      uploadStatusUpdate =
        if (backendChecksTriggered) {
          CompletedValue
        } else {
          CompletedWithIssuesValue
        }
      _ <- consignmentStatusService.updateConsignmentStatus(ConsignmentStatusInput(consignmentId, UploadType.id, Some(uploadStatusUpdate.value), None, None), token)
    } yield backendChecksTriggered
  }

  def fileCheckProgress(consignmentId: UUID): Action[AnyContent] = secureAction.async { implicit request =>
    val token = request.token.bearerAccessToken
    consignmentService
      .fileCheckProgressSummary(consignmentId, token)
      .map { progress =>
        val json = progress.asJson
          .mapObject(
            _.add(
              "backendChecksFailed",
              Json.fromBoolean({
                val clientChecksStatus = progress.consignmentStatuses.find(_.statusType == ClientChecksType.id).map(_.value).getOrElse("")
                // Defaults to InProgress because the server FFID status is created by getFiles; if absent, getFiles itself failed.
                val serverFFIDStatus = progress.consignmentStatuses.find(_.statusType == ServerFFIDType.id).map(_.value).getOrElse(InProgressValue.value)
                backendChecksFailed(clientChecksStatus, serverFFIDStatus)
              })
            )
          )
        Ok(json.noSpaces)
      }
      .recover { case exception: Exception =>
        // A retryable response keeps the poller alive; a 500 would stop the page progressing.
        logger.error(s"Failed to get the file check progress for consignment $consignmentId", exception)
        ServiceUnavailable(Json.obj("error" -> Json.fromString("Could not retrieve file check progress")).noSpaces)
      }
  }

  def transferProgress(consignmentId: UUID): Action[AnyContent] = judgmentUserAndTypeAction(consignmentId) { implicit request: Request[AnyContent] =>
    for {
      fileCheck <- getFileChecksProgress(request, consignmentId)
      result <- {
        if (fileCheck.isComplete) {
          if (fileCheck.allChecksSucceeded) {
            for {
              consignmentStatuses <- consignmentStatusService.getConsignmentStatuses(consignmentId, request.token.bearerAccessToken)
              exportStatus = consignmentStatusService.getStatusValues(consignmentStatuses, ExportType).values.headOption.flatten
              // Export is set to InProgress before the step function is started, so only report it once the trigger is confirmed.
              confirmedExportStatus <- exportStatus match {
                case Some(InProgressValue.value) => confirmJudgmentExportTriggered(consignmentId).map(triggered => if (triggered) InProgressValue.value else "")
                case status                      => Future.successful(status.getOrElse(""))
              }
            } yield TransferProgress(CompletedValue.value, confirmedExportStatus)
          } else {
            Future(TransferProgress(CompletedWithIssuesValue.value))
          }
        } else {
          Future(TransferProgress(InProgressValue.value))
        }
      }
    } yield Ok(result.asJson.noSpaces)
  }

  private def confirmJudgmentExportTriggered(consignmentId: UUID)(implicit request: Request[AnyContent]): Future[Boolean] = {
    (for {
      consignmentRef <- consignmentService.getConsignmentRef(consignmentId, request.token.bearerAccessToken)
      triggered <- consignmentExportService.triggerJudgmentExport(consignmentId, consignmentRef, request.token)
    } yield triggered).recover { case exception: Exception =>
      logger.error(s"Failed to confirm the export was triggered for consignment $consignmentId", exception)
      false
    }
  }

  def fileChecksPage(consignmentId: UUID, uploadFailed: Option[String], error: Option[String] = None): Action[AnyContent] = standardUserAndTypeAction(consignmentId) {
    implicit request: Request[AnyContent] =>
      val token = request.token.bearerAccessToken
      for {
        reference <- consignmentService.getConsignmentRef(consignmentId, token)
        result <- uploadFailed match {
          case Some("true") => handleFailedUpload(consignmentId, reference, isJudgmentUser = false, token, error)
          case _            => handleSuccessfulUpload(consignmentId, reference, isJudgmentUser = false)
        }
      } yield result
  }

  def judgmentFileChecksPage(consignmentId: UUID, uploadFailed: Option[String], error: Option[String] = None): Action[AnyContent] = judgmentUserAndTypeAction(consignmentId) {
    implicit request: Request[AnyContent] =>
      val token = request.token.bearerAccessToken
      for {
        reference <- consignmentService.getConsignmentRef(consignmentId, token)
        result <- uploadFailed match {
          case Some("true") => handleFailedUpload(consignmentId, reference, isJudgmentUser = true, token, error)
          case _            => handleSuccessfulUpload(consignmentId, reference, isJudgmentUser = true)
        }
      } yield result
  }

  def judgmentCompleteTransfer(consignmentId: UUID): Action[AnyContent] = judgmentUserAndTypeAction(consignmentId) { implicit request: Request[AnyContent] =>
    for {
      _ <- waitForFileChecksToBeCompleted(consignmentId)
      result <- JudgmentCompleteTransfer(consignmentId)
    } yield Ok(result)
  }

  private def handleSuccessfulUpload(consignmentId: UUID, reference: String, isJudgmentUser: Boolean)(implicit request: Request[AnyContent]) = {
    val token = request.token.bearerAccessToken
    (for {
      statuses <- consignmentStatusService.getConsignmentStatuses(consignmentId, token)
      result <-
        if ({
          val clientChecksStatus = consignmentStatusService.getStatusValues(statuses, ClientChecksType).values.headOption.flatten.getOrElse("")
          val serverFFIDStatus = consignmentStatusService.getStatusValues(statuses, ServerFFIDType).values.headOption.flatten.getOrElse(InProgressValue.value)
          backendChecksFailed(clientChecksStatus, serverFFIDStatus)
        }) {
          Future.successful(Redirect(routes.FileChecksResultsController.fileCheckResultsPage(consignmentId)).uncache())
        } else {
          val uploadStatus = statuses.find(_.statusType == UploadType.id)
          val alreadyTriggered = uploadStatus.exists(status => status.value == CompletedValue.value || status.value == CompletedWithIssuesValue.value)
          for {
            backendChecksTriggered <- if (alreadyTriggered) Future.successful(true) else triggerBackendChecks(consignmentId, reference, token)
            fileChecks <-
              if (backendChecksTriggered && !uploadStatus.exists(_.value == CompletedWithIssuesValue.value)) {
                getFileChecksProgress(request, consignmentId)
              } else {
                throw new Exception(s"Backend checks trigger failure for consignment $consignmentId")
              }
          } yield {
            val exportTriggered = consignmentStatusService.getStatusValues(statuses, ExportType).values.headOption.flatten.isDefined
            // The progress page continues the transfer, so a judgment user stays there until the export has been triggered.
            val transferNeedsContinuing = isJudgmentUser && fileChecks.allChecksSucceeded && !exportTriggered
            if (fileChecks.isComplete && !transferNeedsContinuing) {
              Ok(
                views.html.fileChecksProgressAlreadyConfirmed(
                  consignmentId,
                  reference,
                  applicationConfig.frontEndInfo,
                  request.token.name,
                  isJudgmentUser
                )
              ).uncache()
            } else {
              if (isJudgmentUser) {
                Ok(views.html.judgment.judgmentFileChecksProgress(consignmentId, reference, applicationConfig.frontEndInfo, request.token.name)).uncache()
              } else {
                Ok(views.html.standard.fileChecksProgress(consignmentId, reference, applicationConfig.frontEndInfo, request.token.name))
                  .uncache()
              }
            }
          }
        }
    } yield result).recover { case exception: Exception =>
      logger.error(s"Failed to show the file checks page for consignment $consignmentId", exception)
      Ok(views.html.uploadInProgress(consignmentId, reference, "Uploading your records", request.token.name, isJudgmentUser)).uncache()
    }
  }

  private def JudgmentCompleteTransfer(consignmentId: UUID)(implicit request: Request[AnyContent]): Future[String] = {
    for {
      consignmentRef <- consignmentService.getConsignmentRef(consignmentId, request.token.bearerAccessToken)
      consignmentStatuses <- consignmentStatusService.getConsignmentStatuses(consignmentId, request.token.bearerAccessToken)
      exportStatus = consignmentStatusService.getStatusValues(consignmentStatuses, ExportType).values.headOption.flatten
      result <- exportStatus match {
        case Some(InProgressValue.value) | Some(CompletedValue.value) | Some(FailedValue.value) =>
          Future("TransferAlreadyCompleted")
        case None =>
          for {
            fileCheck <- consignmentService.fileCheckProgressSummary(consignmentId, request.token.bearerAccessToken)
            result <-
              if (fileCheck.allChecksSucceeded) {
                val token: Token = request.token
                val bearerAccessToken = token.bearerAccessToken
                val legalCustodyTransferConfirmation = FinalTransferConfirmationData(transferLegalCustody = true)
                for {
                  _ <- confirmTransferService.addFinalTransferConfirmation(consignmentId, bearerAccessToken, legalCustodyTransferConfirmation)
                  _ <- consignmentExportService.updateTransferInitiated(consignmentId, bearerAccessToken)
                  _ <- consignmentExportService.triggerJudgmentExport(consignmentId, consignmentRef, token)
                } yield "Completed"
              } else {
                Future("FileChecksFailed")
              }
          } yield result
        case _ =>
          throw new IllegalStateException(s"Unexpected Export status: $exportStatus for consignment $consignmentId")
      }
    } yield result
  }

  private def waitForFileChecksToBeCompleted(consignmentId: UUID)(implicit request: Request[AnyContent]): Future[Unit] = {
    val totalSleepTime = applicationConfig.fileChecksTotalTimeoutSeconds * 1000 // Total sleep time in milliseconds
    val interval = 2 * 1000 // Interval time in milliseconds (2 seconds)
    val intervals = totalSleepTime / interval

    def checkStatus(remainingIntervals: Int): Future[Unit] = {
      if (remainingIntervals <= 0) {
        Future.unit
      } else {
        getFileChecksProgress(request, consignmentId).flatMap { progress =>
          if (progress.isComplete) {
            Future.unit
          } else {
            Future {
              blocking(Thread.sleep(interval))
            }.flatMap(_ => checkStatus(remainingIntervals - 1))
          }
        }
      }
    }

    checkStatus(intervals)
  }
}

case class FileChecksProgress(
    allChecksSucceeded: Boolean,
    totalFiles: Int,
    avMetadataProgressPercentage: Int,
    checksumProgressPercentage: Int,
    ffidMetadataProgressPercentage: Int
) {
  def isComplete: Boolean = avMetadataProgressPercentage == 100 && checksumProgressPercentage == 100 && ffidMetadataProgressPercentage == 100
}
case class TransferProgress(fileChecksStatus: String, exportStatus: String = "")
