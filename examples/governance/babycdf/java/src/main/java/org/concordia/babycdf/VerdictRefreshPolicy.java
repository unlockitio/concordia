// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

/** maxAge mirrors the selector formula, accepting 0..1000 scanner rounds and a
 * 1ms..1h poll interval. Refresh adds a 65s floor and a ten-round per-cycle cap;
 * scanner N may differ from the selector's 1..50 visible candidates. */
final class VerdictRefreshPolicy {
 static final long MAX_AGE_MILLIS=3_600_000,CAPTURE_BUDGET_MILLIS=130_000,MIN_REFRESH_MILLIS=65_000;
 static final int MAX_REFRESHES_PER_CYCLE=10;
 private VerdictRefreshPolicy(){}
 static long maxAge(long interval,int rounds){
  if(interval<1||interval>MAX_AGE_MILLIS||rounds<0||rounds>1000)throw new IllegalArgumentException("invalid verdict cadence");
  return Math.min(MAX_AGE_MILLIS,interval+Math.max(1,rounds)*CAPTURE_BUDGET_MILLIS);
 }
 // Reserve the collector's 10s issue plus 60s comments plus 60s events deadlines.
 static final long CAPTURE_BUDGET=130_000;
 static long refreshAfter(long interval,int rounds){return refreshAfter(interval,rounds,30_000);}
 static long refreshAfter(long interval,int rounds,long sourceInterval){
  if(sourceInterval<30_000||sourceInterval>3_600_000)throw new IllegalArgumentException("invalid source interval");
  long age=maxAge(interval,rounds),margin=age-sourceInterval-CAPTURE_BUDGET;
  if(margin<MIN_REFRESH_MILLIS)return 0;
  return Math.max(MIN_REFRESH_MILLIS,Math.min(age/2,margin));
 }
}
