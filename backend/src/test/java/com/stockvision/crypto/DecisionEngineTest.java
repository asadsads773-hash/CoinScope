package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static com.stockvision.crypto.DecisionEngine.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class DecisionEngineTest {
    private static final long START=4*DAY;
    private List<Bar> series(int count) {
        List<Bar> rows=new ArrayList<>();
        for(int i=0;i<count;i++) rows.add(new Bar(START+i*STEP,100,105,95,100,100));
        return rows;
    }

    @Test void noFutureBarsAndNoFabricatedConfidence() {
        var rows=series(1500);
        rows.set(1300,new Bar(START+1300*STEP,100,110,92,100,100));
        var before=new DecisionEngine(rows,new TreeMap<>()).signal(1400);
        rows.set(1401,new Bar(START+1401*STEP,150,190,125,180,1));
        var e=new DecisionEngine(rows,new TreeMap<>());
        assertEquals(before,e.signal(1400));
        assertNotNull(before);
        assertEquals(0,before.side());
        Study study=e.study(Map.of(),1,START+1500*STEP);
        assertEquals(72,study.tested());
        assertNull(study.probability());
        assertFalse(study.qualified());
        assertTrue(study.start()<study.valid() && study.valid()<study.split() && study.split()<study.end());
        rows.remove(1000);
        assertNull(new DecisionEngine(rows,new TreeMap<>()).signal(1400));
    }
    @Test void supportAndResistanceAreSymmetricAndRequireClosedHour() {
        for(int side:List.of(1,-1)) {
            var rows=series(1500);
            int i=1403;
            rows.set(1300,new Bar(START+1300*STEP,100,110,90,100,100));
            double level=side==1?90:110;
            double price=level+side;
            rows.set(i-3,new Bar(START+(i-3)*STEP,level,110,90,100,100));
            rows.set(i,new Bar(START+i*STEP,level,Math.max(level,price),Math.min(level,price),price,110));
            Setup signal=new DecisionEngine(rows,new TreeMap<>()).signal(i);
            assertEquals(side,signal.side());
            assertTrue(side*(signal.target()-signal.entry())>0);
            assertTrue(side*(signal.entry()-signal.stop())>0);
            rows.set(i-3,new Bar(START+(i-3)*STEP,100,110,90,100,100));
            assertEquals(0,new DecisionEngine(rows,new TreeMap<>()).signal(i).side());
        }
    }

    @Test void rejectInvalidPricesAndDuplicateTime() {
        assertThrows(IllegalArgumentException.class,()->new Bar(START,1,1,1,Double.NaN,1));
        var rows=series(2);
        rows.add(rows.getFirst());
        assertThrows(IllegalArgumentException.class,()->new DecisionEngine(rows,new TreeMap<>()));
    }

    @Test void bothSidesStopBeforeTargetAndRejectMissingFunding() {
        var rows=series(18);
        Rule rule=new Rule(0,4,"FIXED");
        for(int side:List.of(1,-1)) {
            Setup s=new Setup(START+STEP,side,"test",95,105,1,100,100-side*2,100+side*4,true,true,List.of());
            assertNull(new DecisionEngine(rows,new TreeMap<>()).replay(0,s,rule));
            Fill fill=new DecisionEngine(rows,new TreeMap<>(Map.of(START,0d))).replay(0,s,rule);
            assertEquals("止损",fill.reason());
            assertEquals(-1,fill.net(),.000001);
            assertTrue(fill.stress()<fill.net());
        }
    }

    @Test void fundingIsSignedAndNoOverlappingTrainingSamples() {
        var rows=series(672*12);
        var rates=new TreeMap<Long,Double>();
        for(int i=0;i<rows.size();i+=8) rates.put(START+i*STEP,.001);
        var e=new DecisionEngine(rows,rates);
        Rule rule=new Rule(0,4,"FIXED");
        Map<Integer,Setup> all=new LinkedHashMap<>();
        for(int i=0;i<32;i++) all.put(i,new Setup(START+(i+1)*STEP,1,"test",95,105,1,100,90,120,true,true,List.of()));
        Fill longFill=e.replay(0,all.get(0),rule);
        Fill shortFill=e.replay(0,new Setup(START+STEP,-1,"test",95,105,1,100,110,80,true,true,List.of()),rule);
        assertTrue(longFill.net()<shortFill.net());
        assertEquals("到期",shortFill.reason());
        assertEquals(1,e.study(all,1,START+11*WEEK).train().n());
    }
}
