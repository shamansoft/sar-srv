package net.shamansoft.cookbook.exception;

/**
 * Thrown when user tries to save a recipe but hasn't connected storage
 */
public class StorageNotConnectedException extends RuntimeException {

    public StorageNotConnectedException(String message) {
        super(message);
    }

    public StorageNotConnectedException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * The provider answered 401 to a stored access token: the user removed the app's access before the token expired.
     *
     * @param cause the HTTP error. Keep it: saving reads its status to tell that nothing was written.
     */
    public static StorageNotConnectedException tokenRejected(Throwable cause) {
        return new StorageNotConnectedException(
                "Storage access was revoked or has expired. Please reconnect storage.", cause);
    }
}
