// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** Explicit file-backed credential, confined to the fixed public repository. Never ambient credentials. */
final class IntakeGitHub {
    private static final int MAX_TOKEN_BYTES=4096;
    private final String token;
    private IntakeGitHub(String token) { this.token=token; }
    @Override public String toString() { return "IntakeGitHub[credential redacted]"; }
    static IntakeGitHub configured(Map<String,String> env) throws IOException {
        String file=env.get("INTAKE_GITHUB_TOKEN_FILE");
        if(file==null || file.isBlank()) throw blocked();
        byte[] bytes=new byte[MAX_TOKEN_BYTES+2];
        try {
            Path path=Path.of(file);
            if(!path.isAbsolute() || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(path)) throw blocked();
            // NOFOLLOW on open also rejects a final-component symlink substituted after validation.
            try(SeekableByteChannel channel=Files.newByteChannel(path,Set.of(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS))) {
                ByteBuffer buffer=ByteBuffer.wrap(bytes);
                while(buffer.hasRemaining() && channel.read(buffer)!=-1) { }
                int length=buffer.position();
                if(length>0 && bytes[length-1]=='\n')length--;
                if(length<1 || length>MAX_TOKEN_BYTES)throw blocked();
                for(int i=0;i<length;i++)if(bytes[i]<33 || bytes[i]>126)throw blocked();
                return new IntakeGitHub(new String(bytes,0,length,java.nio.charset.StandardCharsets.US_ASCII));
            }
        } catch(IOException | RuntimeException failure) {
            // Do not include path, file contents, or underlying exception/cause.
            throw blocked();
        } finally { Arrays.fill(bytes,(byte)0); }
    }
    void authorizeRead(HttpRequest.Builder request,URI uri) throws IOException {
        if(uri==null||!"https".equals(uri.getScheme())||!"api.github.com".equals(uri.getRawAuthority())||uri.getUserInfo()!=null||uri.getFragment()!=null)
            throw new IOException("BLOCKED: unsafe GitHub target");
        request.header("Authorization","Bearer "+token);
    }
    private static IOException blocked() {
        return new IOException("BLOCKED: live GitHub requires a readable regular non-symlink INTAKE_GITHUB_TOKEN_FILE containing one bounded ASCII token");
    }
    @FunctionalInterface interface Sender {
        GitHubDiscovery.Response send(HttpRequest request) throws IOException,InterruptedException;
    }
    static HttpClient client() {
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }
    GitHubDiscovery.Transport transport() {
        HttpClient client=client();
        return transport(request->{
            var r=client.send(request,HttpResponse.BodyHandlers.ofInputStream());
            return new GitHubDiscovery.Response(r.statusCode(),r.headers().allValues("Link"),r.body(),r.headers().map());
        });
    }
    GitHubDiscovery.Transport transport(Sender sender) {
        return (uri,timeout)->{
            if(!safeTarget(uri))throw new IOException("BLOCKED: unsafe GitHub target");
            HttpRequest request=HttpRequest.newBuilder(uri).timeout(timeout)
                    .header("Accept","application/vnd.github+json")
                    .header("X-GitHub-Api-Version","2022-11-28")
                    .header("Authorization","Bearer "+token).GET().build();
            try { return sender.send(request); }
            catch(IOException | RuntimeException failure) {
                // HTTP/client exception messages may contain request headers; never propagate them.
                throw new IOException("GitHub transport failed (details redacted)");
            } catch(InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new InterruptedException("GitHub transport interrupted");
            }
        };
    }
    /** Injectable send step, mirroring {@link Sender}, so the failure wrapping is testable offline. */
    @FunctionalInterface interface EvidenceSender {
        HttpResponse<InputStream> send(HttpRequest request) throws IOException,InterruptedException;
    }
    SourceEvidenceFetch.Transport evidenceTransport() {
        HttpClient client=client();
        return evidenceTransport(request->client.send(request,HttpResponse.BodyHandlers.ofInputStream()));
    }
    SourceEvidenceFetch.Transport evidenceTransport(EvidenceSender sender) {
        return (uri,etag)->{
            if(!uri.getPath().startsWith("/repos/canton-foundation/canton-dev-fund/"))throw new IOException("unsafe evidence target");
            var request=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).header("Accept","application/vnd.github+json");
            authorizeRead(request,uri);if(!etag.isEmpty())request.header("If-None-Match",etag);
            try {
                var response=sender.send(request.GET().build());
                byte[] body;try(var input=response.body()){
                    var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
                    try {var reading=executor.submit(()->input.readNBytes(2*1024*1024+1));
                        try{body=reading.get(5,java.util.concurrent.TimeUnit.SECONDS);}
                        catch(java.util.concurrent.TimeoutException timeout){input.close();reading.cancel(true);throw new IOException("evidence body deadline");}
                        catch(java.util.concurrent.ExecutionException failed){throw new IOException("evidence body read failed");}
                    } finally {executor.shutdownNow();}
                }
                if(body.length>2*1024*1024)throw new IOException("evidence response bound");
                String next="";for(String link:response.headers().allValues("Link"))for(String part:link.split(","))
                    if(part.contains("rel=\"next\"")){int a=part.indexOf('<'),b=part.indexOf('>');if(a>=0&&b>a)next=part.substring(a+1,b);}
                return new SourceEvidenceFetch.Response(response.statusCode(),body,response.headers().firstValue("ETag").orElse(""),next,response.headers().map());
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IOException("evidence transport interrupted");}
            // The cause is deliberately NOT attached. An HTTP client exception message can quote the
            // request headers, and the authorization credential is one of them, so retaining the
            // throwable would expose it to every site that prints a chain: printStackTrace, an
            // uncaught exception printed by the JVM, a logger, or String.valueOf on the chain.
            // Only the TYPE chain crosses, carried as the carrier's own message, with no cause.
            catch(IOException failure){throw EvidenceTransportFailure.of(failure);}
        };
    }
    static final URI GRAPHQL=URI.create("https://api.github.com/graphql");
    CommentEditHistory.Transport graphqlTransport() {
        HttpClient client=client();
        return graphqlTransport(request->client.send(request,HttpResponse.BodyHandlers.ofInputStream()));
    }
    CommentEditHistory.Transport graphqlTransport(EvidenceSender sender) {
        return body->{
            var request=HttpRequest.newBuilder(GRAPHQL).timeout(Duration.ofSeconds(10))
                    .header("Accept","application/json").header("Content-Type","application/json");
            authorizeRead(request,GRAPHQL);
            try {
                var response=sender.send(request.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build());
                byte[] bytes;try(var input=response.body()){bytes=input.readNBytes(2*1024*1024+1);}
                if(bytes.length>2*1024*1024)throw new IOException("edit history response bound");
                if(response.statusCode()!=200)throw new IOException("edit history status="+response.statusCode());
                return bytes;
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IOException("edit history transport interrupted");}
            catch(IOException failure){throw EvidenceTransportFailure.of(failure);}
        };
    }
    private static boolean safeTarget(URI uri) {
        if(uri==null || !"https".equals(uri.getScheme()) || !"api.github.com".equals(uri.getRawAuthority())
                || uri.getFragment()!=null || uri.getUserInfo()!=null || uri.toString().length()>4096)return false;
        if(!Set.of("/repos/canton-foundation/canton-dev-fund/pulls","/repos/canton-foundation/canton-dev-fund/issues").contains(uri.getRawPath()))return false;
        String query=uri.getRawQuery();if(query==null)return false;
        Map<String,String> values=new HashMap<>();
        for(String part:query.split("&",-1)) {
            int equals=part.indexOf('=');if(equals<1)return false;
            if(values.putIfAbsent(part.substring(0,equals),part.substring(equals+1))!=null)return false;
        }
        if(!"all".equals(values.get("state")))return false;
        if("100".equals(values.get("per_page"))) {
            if(!Set.of("state","per_page","page").containsAll(values.keySet()))return false;
        } else if("50".equals(values.get("per_page"))) {
            if(!"updated".equals(values.get("sort")) || !"asc".equals(values.get("direction"))
                    || !Set.of("state","per_page","sort","direction","page","after").containsAll(values.keySet()))return false;
            String after=values.get("after");
            if(after!=null && (!uri.getPath().endsWith("/issues") || after.length()>1536
                    || !after.matches("(?:[A-Za-z0-9+/_=-]|%[0-9A-Fa-f]{2})+")))return false;
        } else return false;
        return !values.containsKey("page") || values.get("page").matches("[1-9][0-9]{0,8}");
    }
}
