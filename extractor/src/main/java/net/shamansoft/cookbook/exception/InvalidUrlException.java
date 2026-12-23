package net.shamansoft.cookbook.exception;

/** The submitted page address is not a URL. Reported to the client as HTTP 400. */
public class InvalidUrlException extends IllegalArgumentException {

    public InvalidUrlException(Throwable cause) {
        super("The page address is not a valid absolute URL", cause);
    }
}
