package vn.rikkei.helpdesk.ai;

public class AiBadOutputException extends RuntimeException {
    public AiBadOutputException(String message) { super(message); }
    public AiBadOutputException(String message, Throwable cause) { super(message, cause); }
}
