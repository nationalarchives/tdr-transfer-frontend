const mockGetCheckProgress = {
  getFileChecksProgress: jest.fn().mockResolvedValue(Error("No data")),
  getTransferProgress: jest.fn(),
  getDraftMetadataValidationProgress: jest.fn(),
  getConsignmentId: jest.fn(),
  continueTransfer: jest.fn()
}

const mockVerifyChecksHaveCompleted = {
  haveFileChecksCompleted: jest.fn(),
  hasDraftMetadataValidationCompleted: jest.fn(),
  hasJudgmentTransferCompleted: (progress: any) =>
    jest
      .requireActual("../src/checks/verify-checks-have-completed")
      .hasJudgmentTransferCompleted(progress)
}

const mockRedirectToChecksResults = {
  redirectToChecksResults: jest.fn()
}

import { Checks } from "../src/checks"
import {
  hasDraftMetadataValidationCompleted,
  haveFileChecksCompleted
} from "../src/checks/verify-checks-have-completed"
import { redirectToChecksResults } from "../src/checks/redirect-to-checks-results"

beforeAll(() => {
  //stop console errors from window.location.reload in these tests that arise as described here: https://remarkablemark.org/blog/2018/11/17/mock-window-location/
  console.error = jest.fn()
})

jest.mock("uuid", () => "eb7b7961-395d-4b4c-afc6-9ebcadaf0150")

jest.mock("../src/checks/get-checks-progress", () => mockGetCheckProgress)

jest.mock(
  "../src/checks/verify-checks-have-completed",
  () => mockVerifyChecksHaveCompleted
)

jest.mock(
  "../src/checks/redirect-to-checks-results",
  () => mockRedirectToChecksResults
)
const mockGoToNextPage = jest.fn()

jest.useFakeTimers()

beforeEach(() => {
  jest.clearAllMocks()
  // A pending chain from an earlier test would otherwise count against this one.
  jest.clearAllTimers()
  mockGoToNextPage.mockRestore()
})

const typesOfValidationProgress: {
  [key: string]: {} | null
} = {
  noData: null,
  inProgress: {
    progressStatus: "InProgress"
  },
  completed: {
    progressStatus: "Completed"
  },
  completedWithIssues: {
    progressStatus: "CompletedWithIssues"
  },
  failed: {
    progressStatus: "Failed"
  }
}

const typesOfProgress: {
  [key: string]: {} | Error
} = {
  noData: Error("No file checks progress data available"),
  inProgress: {
    antivirusProcessed: 1,
    checksumProcessed: 2,
    ffidProcessed: 1,
    totalFiles: 2,
    backendChecksFailed: false
  },
  complete: {
    antivirusProcessed: 2,
    checksumProcessed: 2,
    ffidProcessed: 2,
    totalFiles: 2,
    backendChecksFailed: false
  },
  backendFailed: {
    antivirusProcessed: 1,
    checksumProcessed: 2,
    ffidProcessed: 1,
    totalFiles: 2,
    backendChecksFailed: true
  }
}

const typesOfTransferProgress: {
  [key: string]: {} | Error
} = {
  noData: Error("No transfer progress data available"),
  inProgress: {
    fileChecksStatus: "InProgress",
    exportStatus: ""
  },
  complete: {
    fileChecksStatus: "Completed",
    exportStatus: "InProgress"
  },
  completedWithoutExport: {
    fileChecksStatus: "Completed",
    exportStatus: ""
  },
  completedWithIssues: {
    fileChecksStatus: "CompletedWithIssues",
    exportStatus: ""
  }
}

const checks = new Checks()

const mockGetDraftMetadataValidationProgress: (progressType: string) => void = (
  progressType
) => {
  mockGetCheckProgress.getDraftMetadataValidationProgress.mockImplementation(
    (_) => typesOfValidationProgress[progressType]
  )
}

const mockGetFileChecksProgress: (progressType: string) => void = (
  progressType: string
) => {
  mockGetCheckProgress.getFileChecksProgress.mockImplementation(
    (_) => typesOfProgress[progressType]
  )
}

const mockTransferProgress: (progressType: string) => void = (
  progressType: string
) => {
  mockGetCheckProgress.continueTransfer.mockResolvedValue("Completed")
  mockGetCheckProgress.getTransferProgress.mockImplementation(
    (_) => typesOfTransferProgress[progressType]
  )
}

test("'updateFileCheckProgress' schedules the first poll with setTimeout", async () => {
  jest.spyOn(global, "setTimeout")
  checks.updateFileCheckProgress(false, mockGoToNextPage)

  expect(setTimeout).toHaveBeenCalledTimes(1)
  expect(setTimeout).toHaveBeenLastCalledWith(expect.any(Function), 10000)
})

test("'updateFileCheckProgress' does not start a poll until the previous one has settled", async () => {
  mockGetFileChecksProgress("inProgress")
  mockVerifyChecksHaveCompleted.haveFileChecksCompleted.mockImplementation(
    () => false
  )

  checks.updateFileCheckProgress(false, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()

  // One request per completed poll, not one per interval tick.
  expect(mockGetCheckProgress.getFileChecksProgress).toHaveBeenCalledTimes(1)

  await jest.runOnlyPendingTimersAsync()
  expect(mockGetCheckProgress.getFileChecksProgress).toHaveBeenCalledTimes(2)
})

test("'updateFileCheckProgress' retries with backoff instead of giving up after a failed read", async () => {
  mockGetFileChecksProgress("noData")
  jest.spyOn(global, "setTimeout")

  checks.updateFileCheckProgress(false, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()

  expect(haveFileChecksCompleted).not.toHaveBeenCalled()
  expect(redirectToChecksResults).not.toHaveBeenCalled()
  expect(setTimeout).toHaveBeenLastCalledWith(expect.any(Function), 20000)

  await jest.runOnlyPendingTimersAsync()
  expect(setTimeout).toHaveBeenLastCalledWith(expect.any(Function), 40000)
})

test("'updateFileCheckProgress' falls back to reloading once reached max number of consecutive poll failures", async () => {
  mockGetFileChecksProgress("noData")

  checks.updateFileCheckProgress(false, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()
  await jest.runOnlyPendingTimersAsync()
  await jest.runOnlyPendingTimersAsync()

  // The third failure reloads instead of scheduling another poll, so the chain stops here.
  expect(mockGetCheckProgress.getFileChecksProgress).toHaveBeenCalledTimes(3)

  await jest.runOnlyPendingTimersAsync()
  expect(mockGetCheckProgress.getFileChecksProgress).toHaveBeenCalledTimes(3)
})

test("'updateFileCheckProgress' keeps polling when a read throws rather than returns an error", async () => {
  // A missing csrfToken threw a TypeError, which silently ended the chain.
  mockGetCheckProgress.getFileChecksProgress.mockImplementation(() =>
    Promise.reject(new TypeError("Cannot read properties of null"))
  )
  jest.spyOn(global, "setTimeout")

  checks.updateFileCheckProgress(false, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()

  expect(setTimeout).toHaveBeenLastCalledWith(expect.any(Function), 20000)

  await jest.runOnlyPendingTimersAsync()
  expect(mockGetCheckProgress.getFileChecksProgress).toHaveBeenCalledTimes(2)
})

test("'updateDraftMetadataValidationProgress' schedules the first poll with setTimeout", async () => {
  jest.spyOn(global, "setTimeout")
  checks.updateDraftMetadataValidationProgress()

  expect(setTimeout).toHaveBeenCalledTimes(1)
  expect(setTimeout).toHaveBeenLastCalledWith(expect.any(Function), 5000)
})

test("'updateDraftMetadataValidationProgress' keeps polling after a failed read and redirects once validation completes", async () => {
  mockGetCheckProgress.getDraftMetadataValidationProgress
    .mockImplementationOnce(() =>
      Error("Retrieving progress failed: Bad Gateway")
    )
    .mockImplementationOnce(() => typesOfValidationProgress["completed"])
  mockVerifyChecksHaveCompleted.hasDraftMetadataValidationCompleted.mockImplementation(
    () => true
  )
  jest.spyOn(global, "setTimeout")

  checks.updateDraftMetadataValidationProgress()
  await jest.runOnlyPendingTimersAsync()

  expect(redirectToChecksResults).not.toHaveBeenCalled()
  expect(setTimeout).toHaveBeenLastCalledWith(expect.any(Function), 10000)

  await jest.runOnlyPendingTimersAsync()
  expect(redirectToChecksResults).toHaveBeenCalled()
})

test("'updateDraftMetadataValidationProgress' falls back to reloading once reached max number of consecutive poll failures", async () => {
  mockGetCheckProgress.getDraftMetadataValidationProgress.mockImplementation(
    () => Error("Retrieving progress failed")
  )

  checks.updateDraftMetadataValidationProgress()
  await jest.runOnlyPendingTimersAsync()
  await jest.runOnlyPendingTimersAsync()
  await jest.runOnlyPendingTimersAsync()

  expect(
    mockGetCheckProgress.getDraftMetadataValidationProgress
  ).toHaveBeenCalledTimes(3)

  await jest.runOnlyPendingTimersAsync()
  expect(
    mockGetCheckProgress.getDraftMetadataValidationProgress
  ).toHaveBeenCalledTimes(3)
})

test("'updateDraftMetadataValidationProgress' keeps polling when a read throws an error", async () => {
  mockGetCheckProgress.getDraftMetadataValidationProgress.mockImplementation(
    () => Promise.reject(new TypeError("Failed to fetch"))
  )

  checks.updateDraftMetadataValidationProgress()
  await jest.runOnlyPendingTimersAsync()
  await jest.runOnlyPendingTimersAsync()

  expect(
    mockGetCheckProgress.getDraftMetadataValidationProgress
  ).toHaveBeenCalledTimes(2)
})

test("'updateFileCheckProgress' redirects a standard user to the results page if all checks are complete", async () => {
  const consignmentId = "e25438db-4bfb-41c9-8fff-6f2e4cca6421"
  mockGetCheckProgress.getConsignmentId.mockImplementation(() => consignmentId)

  mockGetFileChecksProgress("complete")

  mockVerifyChecksHaveCompleted.haveFileChecksCompleted.mockImplementation(
    () => true
  )

  checks.updateFileCheckProgress(false, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()

  expect(haveFileChecksCompleted).toHaveBeenCalled()
  expect(redirectToChecksResults).toHaveBeenCalled()
})

test("'updateDraftMetadataValidationProgress' redirects a standard user to the results page if all checks are 'completed'", async () => {
  const consignmentId = "e25438db-4bfb-41c9-8fff-6f2e4cca6421"
  mockGetCheckProgress.getConsignmentId.mockImplementation(() => consignmentId)

  mockGetDraftMetadataValidationProgress("completed")

  mockVerifyChecksHaveCompleted.hasDraftMetadataValidationCompleted.mockImplementation(
    () => true
  )

  checks.updateDraftMetadataValidationProgress()
  await jest.runOnlyPendingTimersAsync()

  expect(hasDraftMetadataValidationCompleted).toHaveBeenCalled()
  expect(redirectToChecksResults).toHaveBeenCalled()
})

test("'updateDraftMetadataValidationProgress' redirects a standard user to the results page if all checks are 'completedWithIssues'", async () => {
  const consignmentId = "e25438db-4bfb-41c9-8fff-6f2e4cca6421"
  mockGetCheckProgress.getConsignmentId.mockImplementation(() => consignmentId)

  mockGetDraftMetadataValidationProgress("completedWithIssues")

  mockVerifyChecksHaveCompleted.hasDraftMetadataValidationCompleted.mockImplementation(
    () => true
  )

  checks.updateDraftMetadataValidationProgress()
  await jest.runOnlyPendingTimersAsync()

  expect(hasDraftMetadataValidationCompleted).toHaveBeenCalled()
  expect(redirectToChecksResults).toHaveBeenCalled()
})

test("'updateFileCheckProgress' does not redirect a standard user if the checks are in progress", async () => {
  const consignmentId = "e25438db-4bfb-41c9-8fff-6f2e4cca6421"
  mockGetCheckProgress.getConsignmentId.mockImplementation(() => consignmentId)
  mockGetFileChecksProgress("inProgress")

  mockVerifyChecksHaveCompleted.haveFileChecksCompleted.mockImplementation(
    () => false
  )
  checks.updateFileCheckProgress(false, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()

  expect(haveFileChecksCompleted).toHaveBeenCalled()
  expect(redirectToChecksResults).not.toHaveBeenCalled()
})

test("'updateDraftMetadataValidationProgress' does not redirect a standard user if the checks are in progress", async () => {
  const consignmentId = "e25438db-4bfb-41c9-8fff-6f2e4cca6421"
  mockGetCheckProgress.getConsignmentId.mockImplementation(() => consignmentId)
  mockGetDraftMetadataValidationProgress("inProgress")

  mockVerifyChecksHaveCompleted.hasDraftMetadataValidationCompleted.mockImplementation(
    () => false
  )
  checks.updateDraftMetadataValidationProgress()
  await jest.runOnlyPendingTimersAsync()

  expect(hasDraftMetadataValidationCompleted).toHaveBeenCalled()
  expect(redirectToChecksResults).not.toHaveBeenCalled()
})

test("'updateFileCheckProgress' does not redirect a standard user if no file checks information is returned", async () => {
  const consignmentId = "e25438db-4bfb-41c9-8fff-6f2e4cca6421"
  mockGetCheckProgress.getConsignmentId.mockImplementation(() => consignmentId)
  mockGetFileChecksProgress("noData")

  mockVerifyChecksHaveCompleted.haveFileChecksCompleted.mockImplementation(
    () => false
  )
  checks.updateFileCheckProgress(false, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()

  expect(haveFileChecksCompleted).not.toHaveBeenCalled()
  expect(redirectToChecksResults).not.toHaveBeenCalled()
})

test("'updateDraftMetadataValidationProgress' does not redirect a standard user if no file checks information is returned", async () => {
  const consignmentId = "e25438db-4bfb-41c9-8fff-6f2e4cca6421"
  mockGetCheckProgress.getConsignmentId.mockImplementation(() => consignmentId)
  mockGetDraftMetadataValidationProgress("noData")

  mockVerifyChecksHaveCompleted.hasDraftMetadataValidationCompleted.mockImplementation(
    () => false
  )
  checks.updateDraftMetadataValidationProgress()
  await jest.runOnlyPendingTimersAsync()

  expect(hasDraftMetadataValidationCompleted).toHaveBeenCalled()
  expect(redirectToChecksResults).not.toHaveBeenCalled()
})

test("'updateFileCheckProgress' short-circuits the standard-user poll when backendChecksFailed is true", async () => {
  const consignmentId = "e25438db-4bfb-41c9-8fff-6f2e4cca6421"
  mockGetCheckProgress.getConsignmentId.mockImplementation(() => consignmentId)
  mockGetFileChecksProgress("backendFailed")

  mockVerifyChecksHaveCompleted.haveFileChecksCompleted.mockImplementation(
    () => false
  )
  jest.spyOn(global, "setTimeout")
  checks.updateFileCheckProgress(false, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()

  // The terminal-failure branch must skip the progress/redirect logic and stop polling.
  expect(haveFileChecksCompleted).not.toHaveBeenCalled()
  expect(redirectToChecksResults).not.toHaveBeenCalled()
  expect(setTimeout).toHaveBeenCalledTimes(1)
})

test("'updateFileCheckProgress' calls goToNextPage for a judgment user, if all checks are complete", async () => {
  const consignmentId = "e25438db-4bfb-41c9-8fff-6f2e4cca6421"
  mockGetCheckProgress.getConsignmentId.mockImplementation(() => consignmentId)

  mockTransferProgress("complete")

  checks.updateFileCheckProgress(true, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()

  expect(mockGoToNextPage).toHaveBeenCalled()
})

test("'updateFileCheckProgress' does not call goToNextPage for a judgment user if the checks are in progress", async () => {
  const consignmentId = "e25438db-4bfb-41c9-8fff-6f2e4cca6421"
  mockGetCheckProgress.getConsignmentId.mockImplementation(() => consignmentId)
  mockTransferProgress("inProgress")

  checks.updateFileCheckProgress(true, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()

  expect(mockGoToNextPage).not.toHaveBeenCalled()
})

test("'updateFileCheckProgress' calls goToNextPage for a judgment user if the checks completed with issues", async () => {
  mockTransferProgress("completedWithIssues")

  checks.updateFileCheckProgress(true, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()

  expect(mockGoToNextPage).toHaveBeenCalled()
})

test("'updateFileCheckProgress' does not call goToNextPage for a judgment user until the export has been triggered", async () => {
  mockTransferProgress("completedWithoutExport")

  checks.updateFileCheckProgress(true, mockGoToNextPage)
  await jest.advanceTimersByTimeAsync(20000)

  expect(mockGoToNextPage).not.toHaveBeenCalled()
  // Only the initial request; it may still be running on the server, so no retry yet.
  expect(mockGetCheckProgress.continueTransfer).toHaveBeenCalledTimes(1)
})

test("'updateFileCheckProgress' polls every second for a judgment user for a short time after the checks complete", async () => {
  mockTransferProgress("completedWithoutExport")

  checks.updateFileCheckProgress(true, mockGoToNextPage)
  await jest.advanceTimersByTimeAsync(5000)
  expect(mockGetCheckProgress.getTransferProgress).toHaveBeenCalledTimes(1)

  await jest.advanceTimersByTimeAsync(1000)
  expect(mockGetCheckProgress.getTransferProgress).toHaveBeenCalledTimes(2)

  // Back to the normal interval once the fast window has passed.
  await jest.advanceTimersByTimeAsync(14000)
  const callsAfterFastWindow =
    mockGetCheckProgress.getTransferProgress.mock.calls.length
  await jest.advanceTimersByTimeAsync(4000)
  expect(mockGetCheckProgress.getTransferProgress).toHaveBeenCalledTimes(
    callsAfterFastWindow
  )
  await jest.advanceTimersByTimeAsync(1000)
  expect(mockGetCheckProgress.getTransferProgress).toHaveBeenCalledTimes(
    callsAfterFastWindow + 1
  )
})

test("'updateFileCheckProgress' retries continue-transfer for a judgment user if the export has not been triggered", async () => {
  mockTransferProgress("completedWithoutExport")

  checks.updateFileCheckProgress(true, mockGoToNextPage)
  await jest.advanceTimersByTimeAsync(40000)

  expect(mockGetCheckProgress.continueTransfer).toHaveBeenCalledTimes(2)
  expect(mockGoToNextPage).not.toHaveBeenCalled()

  mockTransferProgress("complete")
  await jest.advanceTimersByTimeAsync(5000)

  expect(mockGoToNextPage).toHaveBeenCalledWith("#file-checks-form")
})

test("'updateFileCheckProgress' backs off between continue-transfer retries for a judgment user", async () => {
  mockTransferProgress("completedWithoutExport")
  mockGetCheckProgress.continueTransfer.mockResolvedValue(
    Error("Failed to continue transfer: Bad Gateway")
  )

  checks.updateFileCheckProgress(true, mockGoToNextPage)
  await jest.advanceTimersByTimeAsync(40000)
  expect(mockGetCheckProgress.continueTransfer).toHaveBeenCalledTimes(2)

  // The first retry waits 30 seconds before the next.
  await jest.advanceTimersByTimeAsync(20000)
  expect(mockGetCheckProgress.continueTransfer).toHaveBeenCalledTimes(2)
  await jest.advanceTimersByTimeAsync(5000)
  expect(mockGetCheckProgress.continueTransfer).toHaveBeenCalledTimes(3)

  // The second waits 60 seconds.
  await jest.advanceTimersByTimeAsync(55000)
  expect(mockGetCheckProgress.continueTransfer).toHaveBeenCalledTimes(3)
  await jest.advanceTimersByTimeAsync(5000)
  expect(mockGetCheckProgress.continueTransfer).toHaveBeenCalledTimes(4)
})

test("'updateFileCheckProgress' does not send another continue-transfer while a retry is still running", async () => {
  mockTransferProgress("completedWithoutExport")
  mockGetCheckProgress.continueTransfer
    .mockResolvedValueOnce("Completed")
    .mockImplementation(() => new Promise(() => {}))

  checks.updateFileCheckProgress(true, mockGoToNextPage)
  await jest.advanceTimersByTimeAsync(300000)

  expect(mockGetCheckProgress.continueTransfer).toHaveBeenCalledTimes(2)
})

test("'updateFileCheckProgress' does not call goToNextPage for a judgment user if no file checks information is returned", async () => {
  const consignmentId = "e25438db-4bfb-41c9-8fff-6f2e4cca6421"
  mockGetCheckProgress.getConsignmentId.mockImplementation(() => consignmentId)
  mockTransferProgress("noData")

  checks.updateFileCheckProgress(true, mockGoToNextPage)
  await jest.runOnlyPendingTimersAsync()

  expect(mockGoToNextPage).not.toHaveBeenCalled()
})
