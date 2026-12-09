// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import com.fasterxml.jackson.databind.*;

/** Collection watermarks are observations, never opening capabilities. */
final class SourceCollectionJournal {
 private static final ObjectMapper JSON=new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder().enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
 private final Path root,file;private final Map<Long,Instant> collected=new TreeMap<>();
 private final Map<String,Instant> roundUpdates=new TreeMap<>(),roundObservations=new TreeMap<>();
 synchronized boolean unchanged(String round,Instant updated){return updated!=null&&updated.equals(roundUpdates.get(round));}
 synchronized Instant observed(String round){return roundObservations.get(round);}
 synchronized void collected(String round,Instant updated,Instant observed)throws IOException {
  if(round==null||round.isBlank()||round.length()>1024||updated==null||observed==null)throw new IOException("invalid round watermark");
  if(!roundUpdates.containsKey(round)&&roundUpdates.size()>=2000)throw new IOException("round watermark bound");
  roundUpdates.put(round,updated);roundObservations.put(round,observed);persist(new TreeMap<>(collected));
 }
 SourceCollectionJournal(Path root,String name)throws IOException {
  this.root=IntakeLedger.validateJournal(root);file=this.root.resolve(name);
  if(!Files.exists(file,LinkOption.NOFOLLOW_LINKS))return;
  if(Files.isSymbolicLink(file)||!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)>262144)throw new IOException("unsafe collection journal");
  var document=JSON.readTree(Files.readAllBytes(file));
  if(document==null||!document.isArray()||(document.size()<2||document.size()>5)||!document.get(0).asText().equals("babycdf-source-collection/v1")||!document.get(1).isObject()||document.get(1).size()>2000)throw new IOException("invalid collection journal");
  if(document.size()>=3){
   if(!document.get(2).isTextual()||(!document.get(2).textValue().equals("none")&&!document.get(2).textValue().matches("[0-9a-f]{64}")))throw new IOException("invalid collection manifest");
   manifest=document.get(2).textValue();
  }
  if(document.size()>=4){
   if(!document.get(3).isObject()||document.get(3).size()>2000)throw new IOException("invalid collection observations");
   var times=document.get(3).fields();while(times.hasNext()){var entry=times.next();try{
    if(!entry.getKey().matches("[1-9][0-9]{0,18}")||!entry.getValue().isTextual())throw new IllegalArgumentException();
    observations.put(Long.parseLong(entry.getKey()),Instant.parse(entry.getValue().textValue()));
   }catch(RuntimeException invalid){throw new IOException("invalid collection observation",invalid);}}
  }
  if(document.size()==5){
   if(!document.get(4).isObject()||document.get(4).size()>2000)throw new IOException("invalid round watermarks");
   var rounds=document.get(4).fields();while(rounds.hasNext()){var entry=rounds.next();var value=entry.getValue();try{
    if(entry.getKey().isBlank()||entry.getKey().length()>1024||!value.isArray()||value.size()!=2||!value.get(0).isTextual()||!value.get(1).isTextual())throw new IllegalArgumentException();
    roundUpdates.put(entry.getKey(),Instant.parse(value.get(0).textValue()));roundObservations.put(entry.getKey(),Instant.parse(value.get(1).textValue()));
   }catch(RuntimeException invalid){throw new IOException("invalid round watermark",invalid);}}
  }
  var entries=document.get(1).fields();
  while(entries.hasNext()){
   var entry=entries.next();try{
    if(!entry.getKey().matches("[1-9][0-9]{0,18}")||!entry.getValue().isTextual())throw new IllegalArgumentException();
    collected.put(Long.parseLong(entry.getKey()),Instant.parse(entry.getValue().textValue()));
   }catch(RuntimeException invalid){throw new IOException("invalid collection watermark",invalid);}
  }
 }
 synchronized boolean unchanged(long number,Instant updated){return updated!=null&&updated.equals(collected.get(number));}
 private String manifest="unknown";
 private final Map<Long,Instant> observations=new TreeMap<>();
 synchronized Instant observed(long number){return observations.get(number);}
 synchronized void collected(long number,Instant updated,Instant observed)throws IOException {observations.put(number,observed);collected(number,updated);}
 synchronized boolean manifestUnchanged(String digest){return manifest.equals(digest);}
 synchronized void manifest(String digest)throws IOException {
  if(!digest.equals("none")&&!digest.matches("[0-9a-f]{64}"))throw new IOException("invalid collection manifest");
  manifest=digest;
 }

 synchronized void collected(long number,Instant updated)throws IOException {
  if(number<1||updated==null)throw new IOException("invalid collection watermark");
  if(!collected.containsKey(number)&&collected.size()>=2000)throw new IOException("collection journal bound");
  var next=new TreeMap<>(collected);next.put(number,updated);persist(next);
 }
 private void persist(TreeMap<Long,Instant> next)throws IOException {
  var values=new TreeMap<String,String>();next.forEach((key,value)->values.put(key.toString(),value.toString()));
  var observedValues=new TreeMap<String,String>();observations.forEach((key,value)->observedValues.put(key.toString(),value.toString()));
  var roundValues=new TreeMap<String,List<String>>();roundUpdates.forEach((key,value)->roundValues.put(key,List.of(value.toString(),roundObservations.get(key).toString())));
  byte[] bytes=JSON.writeValueAsBytes(!roundValues.isEmpty()?List.of("babycdf-source-collection/v1",values,manifest.equals("unknown")?"none":manifest,observedValues,roundValues):observations.isEmpty()?(manifest.equals("unknown")?List.of("babycdf-source-collection/v1",values):List.of("babycdf-source-collection/v1",values,manifest)):List.of("babycdf-source-collection/v1",values,manifest.equals("unknown")?"none":manifest,observedValues));if(bytes.length>262144)throw new IOException("collection journal byte bound");
  Path temporary=Files.createTempFile(root,"collection-pending-",".json",java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
  try(var channel=FileChannel.open(temporary,StandardOpenOption.WRITE)){var buffer=java.nio.ByteBuffer.wrap(bytes);while(buffer.hasRemaining())channel.write(buffer);channel.force(true);}
  if(Files.isSymbolicLink(file))throw new IOException("unsafe collection journal target");
  Files.move(temporary,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
  try(var channel=FileChannel.open(root,StandardOpenOption.READ)){channel.force(true);}collected.clear();collected.putAll(next);
 }
}
