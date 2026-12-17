package com.liskovsoft.googlecommon.common.helpers;

import androidx.annotation.Nullable;

import org.chromium.net.NetworkException;

import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import javax.net.ssl.SSLException;

public final class ConnectionErrors {
    public static final String TIMED_OUT = "timed out";
    public static final String NO_ADDRESS = "name not resolved";
    public static final String REFUSED = "refused";
    public static final String UNREACHABLE = "unreachable";
    public static final String DISCONNECTED = "no network";
    public static final String TLS_FAILED = "TLS failed";
    public static final String BROKEN = "connection broken";

    private ConnectionErrors() {
    }

    public static boolean isConnectionError(@Nullable Throwable error) {
        return describe(error) != null;
    }

    @Nullable
    public static String describe(@Nullable Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String description = describeOne(cause);

            if (description != null) {
                return description;
            }

            if (cause.getCause() == cause) {
                break;
            }
        }

        return null;
    }

    @Nullable
    private static String describeOne(Throwable error) {
        if (error instanceof NetworkException) {
            return describeCronet(((NetworkException) error).getErrorCode());
        }

        if (error instanceof SocketTimeoutException) {
            return TIMED_OUT;
        }

        if (error instanceof InterruptedIOException) {
            return null;
        }

        if (error instanceof UnknownHostException) {
            return NO_ADDRESS;
        }

        if (error instanceof NoRouteToHostException) {
            return UNREACHABLE;
        }

        if (error instanceof ConnectException) {
            String message = error.getMessage();
            return message != null && message.contains("ENETUNREACH") ? UNREACHABLE : REFUSED;
        }

        if (error instanceof SSLException) {
            return TLS_FAILED;
        }

        if (error instanceof SocketException) {
            String message = error.getMessage();
            return "Socket closed".equals(message) || "Socket is closed".equals(message) ? null : BROKEN;
        }

        return null;
    }

    @Nullable
    private static String describeCronet(int errorCode) {
        switch (errorCode) {
            case NetworkException.ERROR_HOSTNAME_NOT_RESOLVED:
                return NO_ADDRESS;
            case NetworkException.ERROR_INTERNET_DISCONNECTED:
                return DISCONNECTED;
            case NetworkException.ERROR_TIMED_OUT:
            case NetworkException.ERROR_CONNECTION_TIMED_OUT:
                return TIMED_OUT;
            case NetworkException.ERROR_CONNECTION_REFUSED:
                return REFUSED;
            case NetworkException.ERROR_ADDRESS_UNREACHABLE:
                return UNREACHABLE;
            case NetworkException.ERROR_NETWORK_CHANGED:
            case NetworkException.ERROR_CONNECTION_CLOSED:
            case NetworkException.ERROR_CONNECTION_RESET:
                return BROKEN;
            default:
                return null;
        }
    }
}
