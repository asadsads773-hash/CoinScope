package com.stockvision.crypto;

import java.util.*;

/** A bar's timestamp is its UTC opening time. Every feature is cut at the trigger close. */
final class DecisionEngine {
    static final long STEP = 900_000L, DAY = 96 * STEP, WEEK = 7 * DAY;
    static final String VERSION = "structure-15m-v2";
    static final double COST = .0007; // assumed taker fee and slippage on each leg
    static final int[] HOURS = {4, 8, 12, 24, 48, 72};
    record Bar(long t, double o, double h, double l, double c, double v) {
        Bar {
            if (t % STEP != 0 || !Double.isFinite(o+h+l+c+v) || v < 0 || l <= 0 ||
                    l > Math.min(o,c) || h < Math.max(o,c)) throw new IllegalArgumentException("invalid bar");
        }
    }
    record Setup(long at, int side, String shape, double support, double resistance, double width,
                 double entry, double stop, double target, boolean trend, boolean volume, List<String> reasons) {
        boolean accepts(int filter) {
            return side != 0 && ((filter & 1)==0 || trend) && ((filter & 2)==0 || volume);
        }
    }
    record Rule(int filter, int hours, String exit) {}
    record Fill(long until, double net, double stress, String reason) {}
    record Stats(int n, int wins, double mean, double stress, double drawdown, double rate,
                 double lower, double upper) {}
    record Study(Rule rule, int tested, long start, long valid, long split, long end, Stats train, Stats validation,
                 Stats holdout, Double probability, double threshold, boolean qualified) {}

    private final List<Bar> rows;
    private final NavigableMap<Long,Double> funding;
    private final int[] gaps;
    DecisionEngine(List<Bar> rows, NavigableMap<Long,Double> funding) {
        this.rows = rows;
        this.funding = funding;
        gaps = new int[rows.size()];
        for (int i=1; i<rows.size(); i++) {
            long delta = rows.get(i).t - rows.get(i-1).t;
            if (delta <= 0) throw new IllegalArgumentException("unordered bars");
            gaps[i] = gaps[i-1] + (delta == STEP ? 0 : 1);
        }
    }
    static long monday(long t) { return Math.floorDiv(t+3*DAY,WEEK)*WEEK-3*DAY; }

    Setup signal(int i) {
        Bar b = rows.get(i);
        long at = b.t+STEP;
        int w = i-(int)((at-monday(at))/STEP);
        int d = i-(int)((at%DAY)/STEP);
        int h = i-(int)((at%(4*STEP))/STEP);
        int k = i-(int)((at%(16*STEP))/STEP);
        if (w < 672 || gaps[i]!=gaps[w-672]) return null;
        double weekly = rows.get(w).c/rows.get(w-672).c-1;
        double daily = rows.get(d).c/rows.get(d-96*3).c-1;
        double lo = Double.MAX_VALUE, hi = 0, atr = 0, volume = 0;
        // Exclude the last closed 4H bar so a retest can be distinguished from a new extreme.
        for (int j=k-16; j>k-16*21; j-=16) {
            double top = rows.get(j-16).c, bottom = top;
            for (int m=j; m>j-16; m--) {
                Bar r = rows.get(m);
                hi = Math.max(hi,r.h);
                lo = Math.min(lo,r.l);
                top = Math.max(top,r.h);
                bottom = Math.min(bottom,r.l);
            }
            atr += (top-bottom)/20;
        }
        if (atr <= 0 || hi-lo <= atr) return null;
        for (int j=i-20; j<i; j++) volume += rows.get(j).v/20;
        double width = atr*.25, prev = rows.get(k-16).c, last = rows.get(k).c;
        boolean above = last > hi+width && prev <= hi;
        boolean below = last < lo-width && prev >= lo;
        double buy = above ? hi : lo, sell = below ? lo : hi;
        boolean up = b.l <= buy+width && b.c > buy && b.c > b.o;
        boolean down = b.h >= sell-width && b.c < sell && b.c < b.o;
        int side = up ? 1 : down ? -1 : 0;
        List<String> why = new ArrayList<>();
        why.add("周线"+(weekly>0?"偏强":weekly<0?"偏弱":"持平")+"，近三个完整交易日"+(daily>0?"上涨":daily<0?"下跌":"持平"));
        if (b.v<=0 || volume<=0 || b.v < .2*volume) { side=0; why.add("15 分钟成交量不足"); }
        if (side!=0 && Math.signum(weekly)==-side && Math.signum(daily)==-side) {
            side=0; why.add("周线与日线同时反向，暂停入场");
        }
        if (side!=0 && (rows.get(h).c-rows.get(h-3).o)*side<=0) {
            why.add("等待完整 1 小时 K 线同向确认"); side=0;
        }
        double level = up ? buy : sell;
        if (side!=0 && Math.abs(b.c-level)>2*width) {
            why.add("已离开触发区，等待回测，不追价"); side=0;
        }
        String shape = side>0 ? (above?"向上突破回踩":b.l<lo-width?"假跌破收回":"支撑反弹")
                : side<0 ? (below?"向下跌破反抽":b.h>hi+width?"假突破回落":"阻力回落") : "等待";
        double stop = side>0 ? Math.min(b.l,level-width)-.35*atr : Math.max(b.h,level+width)+.35*atr;
        double target = b.c + side*2*Math.abs(b.c-stop);
        if (side==1 && !above) target=Math.min(target,hi-width);
        if (side==-1 && !below) target=Math.max(target,lo+width);
        if (side!=0 && (stop<=0 || target<=0 || side*(target-b.c)<Math.abs(b.c-stop)+4*COST*b.c)) {
            why.add("扣除预估费用和滑点后目标空间不足"); side=0;
        }
        if (side!=0) why.add("4 小时"+shape+"，1 小时同向，15 分钟已收盘确认");
        else if (why.size()==1) why.add("等待 15 分钟在 4 小时关键区收回，并由 1 小时同向确认");
        return new Setup(at,side,side==0?"等待":shape,lo,hi,width,b.c,side==0?0:stop,side==0?0:target,
                side*weekly>0 && side*daily>0,b.v>=volume,why);
    }

    Fill replay(int i, Setup s, Rule rule) {
        if (s.side==0 || i+1>=rows.size() || funding.isEmpty() || funding.firstKey()>s.at) return null;
        double entry=rows.get(i+1).o, stop=s.stop, risk=s.side*(entry-stop);
        if (risk<=0 || Math.abs(entry-s.entry)>s.width || (s.target-entry)*s.side<=0) return null;
        double size=Math.min(200/entry,1/(risk+COST*(entry+stop)));
        double carry=0, realized=0, left=1, costs=entry*COST;
        int end=i+rule.hours*4;
        for(int j=i+1; j<=end && j<rows.size(); j++) {
            Bar b=rows.get(j);
            if(gaps[j]!=gaps[i] || b.v<=0) return null;
            Long last=funding.floorKey(b.t);
            if(last==null || b.t-last>=8*3600000L) return null;
            if(j>i+1) carry+=left*s.side*b.o*funding.getOrDefault(b.t,0d);
            boolean loss=s.side>0 ? b.l<=stop : b.h>=stop;
            boolean hit=s.side>0 ? b.h>=s.target : b.l<=s.target;
            if(loss || hit || j==end) {
                double price=loss ? (s.side>0 ? Math.min(stop,b.o):Math.max(stop,b.o)) : hit ? s.target : b.c;
                costs+=left*COST*price;
                double gross=realized+left*s.side*(price-entry)-carry;
                return new Fill(b.t+STEP,size*(gross-costs),size*(gross-2*costs),loss?"止损":hit?"止盈":"到期");
            }
            if(rule.exit.equals("TRAIL")) stop=s.side>0 ? Math.max(stop,b.c-risk) : Math.min(stop,b.c+risk);
            if(rule.exit.equals("HALF") && left==1 && s.side*(b.c-entry)>=risk) {
                realized=.5*s.side*(b.c-entry);
                costs+=.5*COST*b.c;
                left=.5;
            }
        }
        return null;
    }

    static Stats stats(List<Fill> samples) {
        double net=0, stress=0, peak=0, dd=0;
        int n=samples.size(), wins=0;
        for (Fill f:samples) {
            net+=f.net; stress+=f.stress; peak=Math.max(peak,net); dd=Math.max(dd,peak-net);
            if(f.net>0) wins++;
        }
        if(n==0) return new Stats(0,0,0,0,0,0,0,1);
        double p=(double)wins/n, z=1.96, a=1+z*z/n, center=(p+z*z/(2*n))/a;
        double delta=z*Math.sqrt((p*(1-p)+z*z/(4*n))/n)/a;
        return new Stats(n,wins,net/n,stress/n,dd,p,Math.max(0,center-delta),Math.min(1,center+delta));
    }

    private Stats test(Map<Integer,Setup> signals, Rule rule, long start, long end) {
        List<Fill> samples=new ArrayList<>();
        long free=start;
        for(var e:signals.entrySet()) {
            Setup s=e.getValue();
            if(s.at<free || !s.accepts(rule.filter) || s.at+rule.hours*4*STEP>end) continue;
            Fill f=replay(e.getKey(),s,rule);
            if(f!=null){samples.add(f); free=f.until;}
        }
        return stats(samples);
    }

    Map<Integer,Setup> triggers() {
        Map<Integer,Setup> signals=new LinkedHashMap<>();
        for(int i=672;i<rows.size();i++) {
            Setup s=signal(i);
            if(s!=null && s.side!=0) signals.put(i,s);
        }
        return signals;
    }

    Study study(Map<Integer,Setup> all, int side, long now) {
        long end=monday(now);
        // Expand on complete weeks of stored history, never on trade count or profitability.
        long available=Math.min(52,Math.max(11,(end-rows.getFirst().t-14*DAY)/WEEK));
        long start=end-available*WEEK, valid=start+(available*6/11)*WEEK;
        long split=valid+(available*2/11)*WEEK;
        Map<Integer,Setup> signals=new LinkedHashMap<>();
        all.forEach((i,s)->{if(s.side==side && s.at<end) signals.put(i,s);});
        Rule best=new Rule(0,24,"FIXED");
        Stats train=stats(List.of());
        double score=Double.NEGATIVE_INFINITY;
        int tested=0;
        for(int filter=0;filter<4;filter++) for(int hours:HOURS) for(String exit:List.of("FIXED","TRAIL","HALF")) {
            Rule rule=new Rule(filter,hours,exit);
            Stats fit=test(signals,rule,start,valid);
            tested++;
            double merit=fit.stress*Math.sqrt(fit.n)-fit.drawdown/20;
            if(fit.n>=15 && merit>score) { best=rule; score=merit; train=fit; }
        }
        if(train.n==0) train=test(signals,best,start,valid);
        Stats check=test(signals,best,valid,split), unseen=test(signals,best,split,end);
        double threshold=Math.min(.80,.50+check.drawdown/100+Math.max(0,check.mean-check.stress)/5);
        boolean enough=train.n>=15 && check.n>=10 && unseen.n>=30 && Math.abs(check.rate-unseen.rate)<=.15;
        Double p=enough ? (unseen.wins+1d)/(unseen.n+2) : null;
        boolean qualified=enough && p>=threshold && train.stress>0 && check.stress>0 &&
                unseen.stress>0 && unseen.lower>.35 && unseen.drawdown<20 && train.drawdown<20 && check.drawdown<20;
        return new Study(best,tested,start,valid,split,end,train,check,unseen,p,threshold,qualified);
    }
}
