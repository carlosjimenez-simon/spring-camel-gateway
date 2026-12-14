package com.simon.camel.gateway.routes;

import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.model.rest.RestBindingMode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class GatewayRoutes extends RouteBuilder {
	
	@Value("${netty.port:9000}")
    private int nettyPort;
	
	@Value("${netty.context-path:/simon-sprint-camel}")
    private String nettyContextPath;

    // Tamaño máximo de headers HTTP aceptados por Netty (defecto de Netty/Camel: 8192)
    @Value("${netty.max-header-size:32768}")
    private int nettyMaxHeaderSize;

    // Tamaño máximo del body aceptado por Netty (defecto de Camel: 1 MB -> HTTP 413). Aquí: 20 MB
    @Value("${netty.max-content-length:20971520}")
    private long nettyMaxContentLength;

	@Override
    public void configure() throws Exception {
        
        // Configuración REST DSL
        restConfiguration()
            .component("netty-http")  //defecto: servlet
            .host("0.0.0.0") // Permite conexiones desde cualquier IP
            .port(nettyPort)      // Puerto dedicado para el tráfico de alta velocidad
            .contextPath(nettyContextPath)
            .endpointProperty("maxHeaderSize", String.valueOf(nettyMaxHeaderSize))
            .endpointProperty("chunkedMaxContentLength", String.valueOf(nettyMaxContentLength))
            .bindingMode(RestBindingMode.auto);
    }
}