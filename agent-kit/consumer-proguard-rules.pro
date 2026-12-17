# The app server (cc.noharry:agent-app-server) finds the QuickJS engine by class name when Zipline is added by the host.
-keepnames class cc.noharry.agent.exec.js.ZiplineExecEngine
# Zipline is compileOnly in agent-kit: hosts that do not opt into QuickJS never load ZiplineExecEngine.
-dontwarn app.cash.zipline.**

# Official A2A Java SDK is compileOnly in agent-kit: hosts that do not add it never load OfficialA2aClientModule.
-dontwarn java.net.http.HttpClient$Builder
-dontwarn java.net.http.HttpClient$Redirect
-dontwarn java.net.http.HttpClient$Version
-dontwarn java.net.http.HttpClient
-dontwarn java.net.http.HttpHeaders
-dontwarn java.net.http.HttpRequest$BodyPublisher
-dontwarn java.net.http.HttpRequest$BodyPublishers
-dontwarn java.net.http.HttpRequest$Builder
-dontwarn java.net.http.HttpRequest
-dontwarn java.net.http.HttpResponse$BodyHandler
-dontwarn java.net.http.HttpResponse$BodyHandlers
-dontwarn java.net.http.HttpResponse
-dontwarn java.util.ServiceLoader$Provider
-checkdiscard class org.a2aproject.sdk.client.ClientBuilder
-checkdiscard class org.a2aproject.sdk.client.http.JdkA2AHttpClient
-checkdiscard class org.a2aproject.sdk.client.http.JdkA2AHttpClient$*
-dontwarn org.mapstruct.BeanMapping
-dontwarn org.mapstruct.Builder
-dontwarn org.mapstruct.CollectionMappingStrategy
-dontwarn org.mapstruct.Mapper
-dontwarn org.mapstruct.MapperConfig
-dontwarn org.mapstruct.Mapping
-dontwarn org.mapstruct.Mappings
-dontwarn org.mapstruct.NullValuePropertyMappingStrategy
-dontwarn org.mapstruct.ReportingPolicy
