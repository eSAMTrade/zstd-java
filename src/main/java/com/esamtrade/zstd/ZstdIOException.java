package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.function.Supplier;

public class ZstdIOException extends IOException {
    private static final long serialVersionUID = 1809355343095745029L;

    private final long code;

    /**
     * Construct a ZstdIOException from the result of a Zstd library call.
     *
     * The error code and message are automatically looked up using Zstd.getErrorCode and Zstd.getErrorName.
     *
     * @param result the return value of a Zstd library call
     */
    public ZstdIOException(long result) {
        this(Zstd.getErrorCode(result), Zstd.getErrorName(result));
    }

    /**
     * Construct a ZstdIOException with a manually-specified error code and message.
     *
     * No transformation of either the code or message is done. It is advised that one of the Zstd.err*() is used to obtain a stable error code.
     *
     * @param code a Zstd error code
     * @param message the exception's message
     */
    public ZstdIOException(long code, @NotNull String message) {
        super(message);
        this.code = code;
    }

    /** @param messagePrefix what to say before the message of the cause */
    ZstdIOException(@NotNull String messagePrefix, @NotNull ZstdException cause) {
        super(messagePrefix + cause.getMessage(), cause);
        this.code = cause.getErrorCode();
    }

    /** For the streams, which report by this exception what the contexts that they use report by a {@link ZstdException}. */
    static <T> @NotNull T convertFailure(@NotNull Supplier<@NotNull T> action) throws ZstdIOException {
        try {
            return action.get();
        } catch (ZstdException e) {
            throw new ZstdIOException("", e);
        }
    }

    /** Returns the result of a Zstd library call, unless it is an error. */
    static long check(long result) throws ZstdIOException {
        if (Checks.isError(result)) {
            throw new ZstdIOException(result);
        }
        return result;
    }

    /**
     * Get the Zstd error code that caused the exception.
     *
     * This will likely correspond to one of the Zstd.err*() methods, but the Zstd library may return error codes that are not yet stable. In such cases, this method will return
     * the code reported by Zstd, but it will not correspond to any of the Zstd.err*() methods.
     *
     * @return a Zstd error code
     */
    public long getErrorCode() {
        return code;
    }
}
