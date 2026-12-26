package ru.clearbarn.logbuilder.journal;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;

interface HistoryReport extends Closeable {
    void start(String title, List<String> headers) throws IOException;
    void row(List<String> values) throws IOException;
    byte[] finish() throws IOException;
}
