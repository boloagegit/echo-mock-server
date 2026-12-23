package com.echo.config;

import org.apache.coyote.Processor;
import org.apache.coyote.http11.Http11NioProtocol;
import org.apache.coyote.http11.Http11Processor;
import org.apache.tomcat.util.buf.MessageBytes;

import java.nio.charset.StandardCharsets;

/**
 * Accepts underscores in the Host header, such as {@code http://echo_mock:8080}. Container and service names
 * often contain them, and Echo's earlier server accepted them, but Tomcat answers 400 and has no setting for it.
 * Everything else about the name is still checked by Tomcat. Created by Tomcat from the class name.
 */
public final class UnderscoreHostHttp11Protocol extends Http11NioProtocol {

    @Override
    protected Processor createProcessor() {
        return new Http11Processor(this, getAdapter()) {
            @Override
            protected void parseHost(MessageBytes value) {
                String name = value == null || value.isNull() ? null : value.toString();
                if (name == null || name.indexOf('_') < 0) {
                    super.parseHost(value);
                    return;
                }
                // Tomcat checks a copy with a harmless character, then the real name takes its place.
                byte[] checked = name.replace('_', 'x').getBytes(StandardCharsets.ISO_8859_1);
                MessageBytes copy = MessageBytes.newInstance();
                copy.setBytes(checked, 0, checked.length);
                super.parseHost(copy);
                if (getErrorState().isError()) return;
                int length = request.serverName().toString().length();
                request.serverName().setString(name.substring(0, length));
            }
        };
    }
}
