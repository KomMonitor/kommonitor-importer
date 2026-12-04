package org.n52.kommonitor.importer.io.file;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class ReleaseQuotaExceededException extends ResponseStatusException {
    public ReleaseQuotaExceededException() {
        super(HttpStatus.TOO_MANY_REQUESTS,
                "Die Freigabequote ist voll. Versuchen Sie es erneut, sobald bereitgestellte Dateien abgelaufen sind.");
    }
}
