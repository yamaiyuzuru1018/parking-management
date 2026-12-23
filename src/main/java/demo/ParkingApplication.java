package demo;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication @RestController @RequestMapping("/api")
public class ParkingApplication {
 private static final Map<String,List<String>> FIELDS=Map.of(
  "parking_users",List.of("username","phone","status"),
  "parking_areas",List.of("name","location","total_spaces","hourly_rate","status"),
  "parking_spaces",List.of("area_id","code"),
  "vehicles",List.of("user_id","plate","vehicle_type","color"),
  "recharges",List.of("user_id","amount","channel","reference_no")
 );
 private final JdbcTemplate db;
 public ParkingApplication(JdbcTemplate db){this.db=db;}
 public static void main(String[] args){SpringApplication.run(ParkingApplication.class,args);}
 @GetMapping("/{module}") List<Map<String,Object>> list(@PathVariable String module){if(module.equals("parking_records"))return db.queryForList("SELECT * FROM parking_records ORDER BY id DESC");if(module.equals("payments"))return db.queryForList("SELECT * FROM payments ORDER BY id DESC");fields(module);return db.queryForList("SELECT * FROM "+module+" ORDER BY id DESC");}
 @PostMapping("/{module}") @ResponseStatus(HttpStatus.CREATED) @Transactional void create(@PathVariable String module,@RequestBody Map<String,Object> in){if(module.equals("parking_records")){park(in);return;}if(module.equals("recharges")){recharge(in);return;}List<String> cols=fields(module);List<Object> vals=new ArrayList<>();for(String c:cols)vals.add(validate(c,in.get(c)));verify(cols,vals);String marks=String.join(",",Collections.nCopies(cols.size(),"?"));db.update("INSERT INTO "+module+" ("+String.join(",",cols)+") VALUES ("+marks+")",vals.toArray());}
 @PutMapping("/{module}/{id}") void edit(@PathVariable String module,@PathVariable long id,@RequestBody Map<String,Object> in){if(!List.of("parking_users","parking_areas","parking_spaces","vehicles").contains(module))throw error(HttpStatus.METHOD_NOT_ALLOWED,"停车及缴费流水保留历史");List<String> cols=fields(module);List<Object> vals=new ArrayList<>();for(String c:cols)vals.add(validate(c,in.get(c)));verify(cols,vals);vals.add(id);String set=String.join(",",cols.stream().map(c->c+"=?").toList());if(db.update("UPDATE "+module+" SET "+set+" WHERE id=?",vals.toArray())==0)throw error(HttpStatus.NOT_FOUND,"记录不存在");}
 @DeleteMapping("/{module}/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) void delete(@PathVariable String module,@PathVariable long id){if(!List.of("parking_users","parking_areas","parking_spaces","vehicles").contains(module))throw error(HttpStatus.METHOD_NOT_ALLOWED,"停车及缴费流水保留历史");if(db.update("DELETE FROM "+module+" WHERE id=?",id)==0)throw error(HttpStatus.NOT_FOUND,"记录不存在");}
 @PostMapping("/parking_records/{id}/exit") @Transactional void exit(@PathVariable long id){Map<String,Object> record;try{record=db.queryForMap("SELECT r.*,s.area_id FROM parking_records r JOIN parking_spaces s ON s.id=r.space_id WHERE r.id=?",id);}catch(Exception e){throw error(HttpStatus.NOT_FOUND,"停车记录不存在");}if(!"parked".equals(record.get("status")))throw error(HttpStatus.CONFLICT,"车辆当前不在场");LocalDateTime entered=((java.sql.Timestamp)record.get("entered_at")).toLocalDateTime(),now=LocalDateTime.now();long minutes=Math.max(1,Duration.between(entered,now).toMinutes()),hours=Math.max(1,(minutes+59)/60);BigDecimal rate=db.queryForObject("SELECT hourly_rate FROM parking_areas WHERE id=?",BigDecimal.class,record.get("area_id"));BigDecimal fee=rate.multiply(BigDecimal.valueOf(hours));db.update("UPDATE parking_records SET exited_at=?,fee=?,status='unpaid' WHERE id=?",now,fee,id);db.update("UPDATE parking_spaces SET status='available' WHERE id=?",record.get("space_id"));db.update("INSERT INTO payments(parking_record_id,amount) VALUES(?,?)",id,fee);}
 @PostMapping("/payments/{id}/pay") @Transactional void pay(@PathVariable long id){Map<String,Object> p;try{p=db.queryForMap("SELECT p.amount,p.status,r.vehicle_id FROM payments p JOIN parking_records r ON r.id=p.parking_record_id WHERE p.id=?",id);}catch(Exception e){throw error(HttpStatus.NOT_FOUND,"缴费记录不存在");}if(!"pending".equals(p.get("status")))throw error(HttpStatus.CONFLICT,"缴费记录已经处理");int changed=db.update("UPDATE parking_users u SET balance=balance-? WHERE u.id=(SELECT v.user_id FROM vehicles v WHERE v.id=?) AND u.balance>=? AND u.status='active'",p.get("amount"),p.get("vehicle_id"),p.get("amount"));if(changed==0)throw error(HttpStatus.CONFLICT,"用户余额不足或账号不可用");db.update("UPDATE payments SET status='paid',paid_at=? WHERE id=? AND status='pending'",LocalDateTime.now(),id);db.update("UPDATE parking_records SET status='paid' WHERE id=?",db.queryForObject("SELECT parking_record_id FROM payments WHERE id=?",Long.class,id));}
 private void park(Map<String,Object> in){long vehicle=identifier(in.get("vehicle_id")),space=identifier(in.get("space_id"));if(db.queryForList("SELECT v.id FROM vehicles v JOIN parking_users u ON u.id=v.user_id WHERE v.id=? AND u.status='active'",vehicle).isEmpty())throw error(HttpStatus.BAD_REQUEST,"车辆不存在或车主账号不可用");if(db.queryForList("SELECT id FROM parking_records WHERE vehicle_id=? AND status='parked'",vehicle).size()>0)throw error(HttpStatus.CONFLICT,"该车辆已有未出场记录");if(db.queryForList("SELECT s.id FROM parking_spaces s JOIN parking_areas a ON a.id=s.area_id WHERE s.id=? AND s.status='available' AND a.status='open'",space).isEmpty())throw error(HttpStatus.CONFLICT,"车位不可用或停车区域已关闭");int changed=db.update("UPDATE parking_spaces SET status='occupied' WHERE id=? AND status='available'",space);if(changed==0)throw error(HttpStatus.CONFLICT,"车位已被占用");db.update("INSERT INTO parking_records(vehicle_id,space_id,entered_at) VALUES(?,?,?)",vehicle,space,LocalDateTime.now());}
 private void recharge(Map<String,Object> in){long uid=identifier(in.get("user_id"));BigDecimal amount=money(in.get("amount"));if(amount.signum()<=0)throw error(HttpStatus.BAD_REQUEST,"充值金额必须大于零");if(db.update("UPDATE parking_users SET balance=balance+? WHERE id=? AND status='active'",amount,uid)==0)throw error(HttpStatus.BAD_REQUEST,"有效用户不存在");db.update("INSERT INTO recharges(user_id,amount,channel,reference_no) VALUES(?,?,?,?)",uid,amount,text(in.get("channel"),80),text(in.get("reference_no"),100));}
 private void verify(List<String> cols,List<Object> vals){for(int i=0;i<cols.size();i++){String c=cols.get(i),table=c.equals("area_id")?"parking_areas":c.equals("user_id")?"parking_users":null;if(table!=null&&db.queryForList("SELECT id FROM "+table+" WHERE id=?",vals.get(i)).isEmpty())throw error(HttpStatus.BAD_REQUEST,"关联记录不存在");}}
 private List<String> fields(String m){List<String> f=FIELDS.get(m);if(f==null)throw error(HttpStatus.NOT_FOUND,"模块不存在");return f;}
 private Object validate(String c,Object v){if(c.endsWith("_id"))return identifier(v);if(c.equals("total_spaces"))return integer(v,1,100000);if(c.equals("hourly_rate"))return money(v);if(c.equals("status")&&!List.of("active","disabled","open","closed").contains(v))throw error(HttpStatus.BAD_REQUEST,"状态无效");if(c.equals("amount"))return money(v);if(c.equals("status")&&v==null)throw error(HttpStatus.BAD_REQUEST,"状态不能为空");int max=switch(c){case "location"->150;case "name"->120;case "phone"->40;case "plate"->30;default->100;};return text(v,max);}
 private BigDecimal money(Object v){try{BigDecimal n=new BigDecimal(String.valueOf(v));if(n.signum()>=0&&n.scale()<=2)return n;}catch(NumberFormatException ignored){}throw error(HttpStatus.BAD_REQUEST,"金额须为非负数且最多两位小数");}
 private int integer(Object v,int min,int max){try{int n=Integer.parseInt(String.valueOf(v));if(n>=min&&n<=max)return n;}catch(NumberFormatException ignored){}throw error(HttpStatus.BAD_REQUEST,"请输入有效正整数");}
 private long identifier(Object v){try{long n=Long.parseLong(String.valueOf(v));if(n>0)return n;}catch(NumberFormatException ignored){}throw error(HttpStatus.BAD_REQUEST,"请选择有效关联记录");}
 private String text(Object v,int max){if(v instanceof String s&&!s.isBlank()&&s.strip().length()<=max)return s.strip();throw error(HttpStatus.BAD_REQUEST,"必填文本为空或长度超限");}
 private ResponseStatusException error(HttpStatus s,String m){return new ResponseStatusException(s,m);}
 @ExceptionHandler(ResponseStatusException.class) ResponseEntity<Map<String,String>> problem(ResponseStatusException e){return ResponseEntity.status(e.getStatus()).body(Map.of("error",e.getReason()));}
 @ExceptionHandler(DataIntegrityViolationException.class) @ResponseStatus(HttpStatus.CONFLICT) Map<String,String> conflict(){return Map.of("error","关联记录不存在、车位已占用或数据库约束不满足");}
}
