import {
  IDraftMetadataValidationProgress,
  IFileCheckProgress,
  ITransferProgress
} from "./get-checks-progress"

export const haveFileChecksCompleted: (
  fileChecksProgress: IFileCheckProgress
) => boolean = (fileChecksProgress: IFileCheckProgress) => {
  const {
    isBackendChecksCompleted,
    antivirusProcessed,
    checksumProcessed,
    ffidProcessed,
    totalFiles
  } = fileChecksProgress

  return (
    isBackendChecksCompleted &&
    antivirusProcessed == totalFiles &&
    checksumProcessed == totalFiles &&
    ffidProcessed == totalFiles
  )
}

export const hasDraftMetadataValidationCompleted: (
  validationProgress: IDraftMetadataValidationProgress
) => boolean = (validationProgress: IDraftMetadataValidationProgress) => {
  const { progressStatus } = validationProgress

  return progressStatus !== "InProgress"
}

// An empty exportStatus means the export has not been triggered, so the transfer is not complete yet.
export const hasJudgmentTransferCompleted: (
  transferProgress: ITransferProgress
) => boolean = ({ fileChecksStatus, exportStatus }: ITransferProgress) =>
  fileChecksStatus === "CompletedWithIssues" ||
  (fileChecksStatus === "Completed" && Boolean(exportStatus))
