package com.sqlmanager.common.security;

/**
 * Same-shape denial for every project-scoped path (EXP-15A).
 *
 * <p>An absent project, an absent membership and a cross-project identifier must be
 * indistinguishable to the caller, so all of them surface as {@code 404 project.notFound}.
 * Insufficient role on a resource the caller can already see is a {@code 403}, and optimistic
 * concurrency/idempotency failures are {@code 409}s.
 */
public class ProjectAccessException extends RuntimeException {

    private final int status;
    private final String messageKey;

    public ProjectAccessException(int status, String messageKey, String message) {
        super(message);
        this.status = status;
        this.messageKey = messageKey;
    }

    public int getStatus() {
        return status;
    }

    public String getMessageKey() {
        return messageKey;
    }

    public static ProjectAccessException notFound() {
        return new ProjectAccessException(404, "project.notFound", "项目不存在或无权访问");
    }

    public static ProjectAccessException forbidden() {
        return new ProjectAccessException(403, "project.forbidden", "当前用户无权执行该项目操作");
    }

    public static ProjectAccessException conflict(String messageKey, String message) {
        return new ProjectAccessException(409, messageKey, message);
    }

    public static ProjectAccessException invalid(String messageKey, String message) {
        return new ProjectAccessException(400, messageKey, message);
    }
}
