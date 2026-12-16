import {
  hasDraftMetadataValidationCompleted,
  hasJudgmentTransferCompleted,
  haveFileChecksCompleted
} from "./verify-checks-have-completed"
import { redirectToChecksResults } from "./redirect-to-checks-results"
import {
  continueTransfer,
  getDraftMetadataValidationProgress,
  getFileChecksProgress,
  getTransferProgress,
  ITransferProgress
} from "./get-checks-progress"
import { isError } from "../errorhandling"

const FILE_CHECKS_POLL_INTERVAL_MS = 10000
const DRAFT_METADATA_POLL_INTERVAL_MS = 5000
const MAX_POLL_INTERVAL_MS = 120000
const MAX_CONSECUTIVE_POLL_FAILURES = 3
const JUDGMENT_TRANSFER_POLL_INTERVAL_MS = 5000
// The export is usually triggered within a few seconds of the checks completing, so poll quickly for a short time to avoid an extra wait.
const JUDGMENT_TRANSFER_FAST_POLL_INTERVAL_MS = 1000
const JUDGMENT_TRANSFER_FAST_POLL_WINDOW_MS = 15000
// The first continue-transfer can outlive the browser's request and still trigger the export, so wait before retrying to avoid repeating its updates.
const CONTINUE_TRANSFER_RETRY_GRACE_MS = 30000

interface IChecksPollOptions<T> {
  intervalMs: number
  getProgress: () => Promise<T | Error>
  isComplete: (progress: T) => boolean
  shouldReload?: (progress: T) => boolean
}

const pollChecksProgress = <T>({
  intervalMs,
  getProgress,
  isComplete,
  shouldReload = () => false
}: IChecksPollOptions<T>): void => {
  let consecutiveFailures = 0

  const scheduleNextPoll = (delayMs: number) => {
    setTimeout(poll, delayMs)
  }

  const backoffDelayMs = () =>
    Math.min(intervalMs * 2 ** consecutiveFailures, MAX_POLL_INTERVAL_MS)

  const poll = async () => {
    let progress: T | Error
    try {
      progress = await getProgress()
    } catch (err) {
      progress = err instanceof Error ? err : Error(String(err))
    }

    if (isError(progress)) {
      consecutiveFailures += 1
      if (consecutiveFailures >= MAX_CONSECUTIVE_POLL_FAILURES) {
        window.location.reload()
        return
      }
      scheduleNextPoll(backoffDelayMs())
      return
    }

    consecutiveFailures = 0

    if (shouldReload(progress)) {
      window.location.reload()
      return
    }

    if (isComplete(progress)) {
      redirectToChecksResults()
      return
    }

    scheduleNextPoll(intervalMs)
  }

  scheduleNextPoll(intervalMs)
}

export class Checks {
  checkJudgmentTransferProgress: (
    goToNextPage: (formId: string) => void
  ) => void = (goToNextPage: (formId: string) => void) => {
    continueTransfer()

    let exportMissingSince: number | undefined
    let retryInFlight = false
    let retries = 0
    let nextRetryAt = 0

    const retryContinueTransfer = async () => {
      retryInFlight = true
      retries += 1
      // The outcome is read from transfer-progress, so a failure here is retried on a later poll.
      await continueTransfer().catch((err: unknown) => err)
      retryInFlight = false
      nextRetryAt =
        Date.now() +
        Math.min(
          CONTINUE_TRANSFER_RETRY_GRACE_MS * 2 ** (retries - 1),
          MAX_POLL_INTERVAL_MS
        )
    }

    const shouldRetryContinueTransfer = (now: number) =>
      !retryInFlight &&
      exportMissingSince !== undefined &&
      now - exportMissingSince >= CONTINUE_TRANSFER_RETRY_GRACE_MS &&
      now >= nextRetryAt

    const poll = async () => {
      let progress: ITransferProgress | Error
      try {
        progress = await getTransferProgress()
      } catch (err) {
        progress = err instanceof Error ? err : Error(String(err))
      }

      if (!isError(progress)) {
        if (hasJudgmentTransferCompleted(progress)) {
          goToNextPage("#file-checks-form")
          return
        }

        if (progress.fileChecksStatus === "Completed") {
          const now = Date.now()
          exportMissingSince ??= now
          if (shouldRetryContinueTransfer(now)) {
            retryContinueTransfer()
          }
        }
      }

      setTimeout(poll, nextPollDelayMs())
    }

    const nextPollDelayMs = () =>
      exportMissingSince !== undefined &&
      Date.now() - exportMissingSince < JUDGMENT_TRANSFER_FAST_POLL_WINDOW_MS
        ? JUDGMENT_TRANSFER_FAST_POLL_INTERVAL_MS
        : JUDGMENT_TRANSFER_POLL_INTERVAL_MS

    setTimeout(poll, JUDGMENT_TRANSFER_POLL_INTERVAL_MS)
  }

  updateFileCheckProgress: (
    isJudgmentUser: boolean,
    goToNextPage: (formId: string) => void
  ) => void = (
    isJudgmentUser: boolean,
    goToNextPage: (formId: string) => void
  ) => {
    if (isJudgmentUser) {
      this.checkJudgmentTransferProgress(goToNextPage)
      return
    }

    pollChecksProgress({
      intervalMs: FILE_CHECKS_POLL_INTERVAL_MS,
      getProgress: getFileChecksProgress,
      shouldReload: (progress) => Boolean(progress.backendChecksFailed),
      isComplete: haveFileChecksCompleted
    })
  }

  updateDraftMetadataValidationProgress: () => void = () => {
    pollChecksProgress({
      intervalMs: DRAFT_METADATA_POLL_INTERVAL_MS,
      getProgress: getDraftMetadataValidationProgress,
      isComplete: hasDraftMetadataValidationCompleted
    })
  }
}
