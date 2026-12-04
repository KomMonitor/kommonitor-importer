package org.n52.kommonitor.importer.entities;

/** Data returned by a retriever. Close after conversion/import to release any retained source file. */
public class Dataset<T> implements AutoCloseable {
    private final T data;
    private Runnable onClose;

    public Dataset(T data) { this(data, null); }

    public Dataset(T data, Runnable onClose) {
        this.data = data;
        this.onClose = onClose;
    }

    public T getData() { return data; }

    @Override public synchronized void close() {
        if (onClose != null) {
            onClose.run();
            onClose = null;
        }
    }
}
