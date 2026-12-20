package com.starhub.marketing;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

final class MenuOptions {
    record Option(Long id,String kind,String label,int extra) {}
    record Pick(long size,long taste,int qty) {}
    record Selection(String description,int cents,int qty) {}
    private final JdbcTemplate db;

    MenuOptions(JdbcTemplate db) { this.db=db; }

    private static void require(boolean valid) {
        if (!valid) throw new ResponseStatusException(BAD_REQUEST,"规格或口味无效，请检查选项、加价和数量");
    }

    // Caller holds the product row lock. Replaced ids cannot silently reprice an old cart.
    void replace(long item,List<Option> options) {
        require(options!=null && options.size()<=24);
        Set<String> names=new HashSet<>(),groups=new HashSet<>(),free=new HashSet<>();
        for (var o:options) {
            require(o!=null && ("SIZE".equals(o.kind)||"TASTE".equals(o.kind)) && o.label!=null &&
                !o.label.isBlank() && o.label.length()<=24 && o.extra>=0 && o.extra<=100000 &&
                names.add(o.kind+":"+o.label.strip()));
            groups.add(o.kind);
            if (o.extra==0) free.add(o.kind);
        }
        if (!groups.equals(free)) throw new ResponseStatusException(BAD_REQUEST,"每组选项至少保留一项不加价");
        db.update("UPDATE dining_option SET active=FALSE WHERE item_id=? AND active=TRUE",item);
        for (var o:options) db.update("INSERT INTO dining_option(item_id,kind,label,extra) VALUES(?,?,?,?)",
            item,o.kind,o.label.strip(),o.extra);
    }

    void populate(List<Dining.Item> items) {
        if (items.isEmpty()) return;
        Map<Long,List<Option>> byItem=new HashMap<>();
        items.forEach(i->byItem.put(i.id(),i.options()));
        db.query("SELECT item_id,id,kind,label,extra FROM dining_option WHERE active=TRUE AND item_id IN ("+
            String.join(",",Collections.nCopies(items.size(),"?"))+") ORDER BY id",r->{
                byItem.get(r.getLong(1)).add(new Option(r.getLong(2),r.getString(3),r.getString(4),r.getInt(5)));
            },byItem.keySet().toArray());
    }

    int snapshot(String order,long item,int base,int qty,List<Pick> picks) {
        var options=db.query("SELECT id,kind,label,extra FROM dining_option WHERE item_id=? AND active=TRUE FOR UPDATE",
            (r,n)->new Option(r.getLong(1),r.getString(2),r.getString(3),r.getInt(4)),item);
        if (options.isEmpty()) {
            require(picks==null || picks.isEmpty());
            return base*qty;
        }
        require(picks!=null && !picks.isEmpty() && picks.size()<=qty);
        int count=0,total=0;
        Set<String> seen=new HashSet<>();
        for (Pick p:picks) {
            require(p!=null && p.qty>0 && p.qty<=qty && seen.add(p.size+":"+p.taste));
            int cents=base;
            List<String> labels=new ArrayList<>();
            for (String kind:List.of("SIZE","TASTE")) {
                long selected="SIZE".equals(kind)?p.size:p.taste;
                var group=options.stream().filter(o->kind.equals(o.kind)).toList();
                if (group.isEmpty()) { require(selected==0); continue; }
                var option=group.stream().filter(o->o.id==selected).findFirst()
                        .orElseThrow(()->new ResponseStatusException(CONFLICT,"选项已变化，请重新选择"));
                cents+=option.extra;
                labels.add(option.label);
            }
            count+=p.qty;
            require(count<=qty);
            total+=cents*p.qty;
            db.update("INSERT INTO dining_selection(order_id,item_id,description,cents,qty) VALUES(?,?,?,?,?)",
                    order,item,String.join(" · ",labels),cents,p.qty);
        }
        require(count==qty);
        return total;
    }
}
