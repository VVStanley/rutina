from rutina.errors import AppError, ErrorCode


class TaskNotFoundError(AppError):
    code = ErrorCode.TASK_NOT_FOUND
