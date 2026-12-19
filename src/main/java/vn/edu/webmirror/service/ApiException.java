package vn.edu.webmirror.service;

/**
 * Ngoại lệ tầng nghiệp vụ/API mang mã HTTP status rõ ràng (400, 404, 409...).
 */
public class ApiException extends RuntimeException {
    private final int statusCode;

    public ApiException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public int getStatusCode() {
        return statusCode;
    }
}
