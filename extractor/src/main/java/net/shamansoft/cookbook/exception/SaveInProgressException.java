package net.shamansoft.cookbook.exception;

/**
 * Another save of the same page still held its reservation when the wait ended. The caller gets the same 503 as for
 * {@link DatabaseUnavailableException}, but nothing is broken.
 */
public class SaveInProgressException extends DatabaseUnavailableException {
    public SaveInProgressException(String message) {
        super(message);
    }
}
