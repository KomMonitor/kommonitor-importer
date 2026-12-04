package org.n52.kommonitor.importer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
class GlobalProxySecurityTest {
 @Test void managementRedirectDoesNotForwardCallerToken() throws Exception {
  var redirectedRequests=new java.util.concurrent.atomic.AtomicInteger();
  var target=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
  var management=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
  target.createContext("/outside",exchange->{redirectedRequests.incrementAndGet();exchange.sendResponseHeaders(200,-1);exchange.close();});
  management.createContext("/management",exchange->{
   exchange.getResponseHeaders().add("Location","http://127.0.0.1:"+target.getAddress().getPort()+"/outside");
   exchange.sendResponseHeaders(302,-1);exchange.close();
  });
  target.start();management.start();
  try {
   String url="http://127.0.0.1:"+management.getAddress().getPort()+"/management";
   var config=new GlobalProxyConfig();ReflectionTestUtils.setField(config,"dataManagementApiUrl",url);
   SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(Jwt.withTokenValue("test-only").header("alg","none").subject("tester").build()));
   var result=config.restTemplate(new RestTemplateBuilder()).getForEntity(url,String.class);
   org.junit.jupiter.api.Assertions.assertEquals(302,result.getStatusCode().value());
   org.junit.jupiter.api.Assertions.assertEquals(0,redirectedRequests.get());
  } finally {SecurityContextHolder.clearContext();management.stop(0);target.stop(0);}
 }
 @Test void bearerOnlyGoesToConfiguredManagementBase() {
  GlobalProxyConfig config=new GlobalProxyConfig();
  ReflectionTestUtils.setField(config,"dataManagementApiUrl","https://management.invalid/management");
  RestTemplate template=config.restTemplate(new RestTemplateBuilder());
  MockRestServiceServer server=MockRestServiceServer.bindTo(template).build();
  server.expect(requestTo("https://external.invalid/geocode")).andExpect(headerDoesNotExist("Authorization")).andRespond(withSuccess());
  server.expect(requestTo("https://management.invalid/management/public/resources")).andExpect(header("Authorization","Bearer test-only")).andRespond(withSuccess());
  server.expect(requestTo("https://management.invalid/other")).andExpect(headerDoesNotExist("Authorization")).andRespond(withSuccess());
  server.expect(requestTo("https://management.invalid:444/management/resources")).andExpect(headerDoesNotExist("Authorization")).andRespond(withSuccess());
  SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(Jwt.withTokenValue("test-only").header("alg","none").subject("tester").build()));
  try { template.getForObject("https://external.invalid/geocode",String.class); template.getForObject("https://management.invalid/management/public/resources",String.class); template.getForObject("https://management.invalid/other",String.class); template.getForObject("https://management.invalid:444/management/resources",String.class); server.verify(); }
  finally { SecurityContextHolder.clearContext(); }
 }
}
