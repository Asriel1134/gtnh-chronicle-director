package cn.gtnh.chronicle.director;

import java.math.BigDecimal;
import java.util.*;

/** Small strict RFC 8259 codec. No lenient mode, nonfinite values, or duplicate object keys. */
final class Json {
    private final String s; private int p;
    private Json(String s){this.s=s;}
    static Object parse(String s){Json j=new Json(s); Object v=j.value(0); j.ws(); if(j.p!=s.length())throw bad(); return v;}
    private static IllegalArgumentException bad(){return new IllegalArgumentException("无效的 JSON 结构或重复字段");}
    private void ws(){while(p<s.length() && " \r\n\t".indexOf(s.charAt(p))>=0)p++;}
    private boolean eat(char c){ws();if(p<s.length()&&s.charAt(p)==c){p++;return true;}return false;}
    private Object value(int depth){
        if(depth>32)throw bad(); ws(); if(p>=s.length())throw bad(); char c=s.charAt(p);
        if(c=='{'){p++;Map<String,Object> m=new LinkedHashMap<String,Object>();if(eat('}'))return m;
            do {ws();String k=str();if(k.length()>1024||m.containsKey(k)||!eat(':'))throw bad();m.put(k,value(depth+1));}while(eat(',')); if(!eat('}'))throw bad();return m;}
        if(c=='['){p++;List<Object>a=new ArrayList<Object>();if(eat(']'))return a;do{if(a.size()>100000)throw bad();a.add(value(depth+1));}while(eat(','));if(!eat(']'))throw bad();return a;}
        if(c=='"')return str();
        for(String literal:new String[]{"true","false","null"})if(s.startsWith(literal,p)){p+=literal.length();return "null".equals(literal)?null:Boolean.valueOf(literal);}
        int from=p; if(c=='-')p++;
        if(p>=s.length())throw bad(); if(s.charAt(p)=='0')p++;else {if(s.charAt(p)<'1'||s.charAt(p)>'9')throw bad();while(digit())p++;}
        if(p<s.length()&&s.charAt(p)=='.'){p++;if(!digit())throw bad();while(digit())p++;}
        if(p<s.length()&&(s.charAt(p)=='e'||s.charAt(p)=='E')){p++;if(p<s.length()&&(s.charAt(p)=='+'||s.charAt(p)=='-'))p++;if(!digit())throw bad();while(digit())p++;}
        if(p-from>48)throw bad();try{return new BigDecimal(s.substring(from,p));}catch(NumberFormatException e){throw bad();}
    }
    private boolean digit(){return p<s.length()&&s.charAt(p)>='0'&&s.charAt(p)<='9';}
    private String str(){if(p>=s.length()||s.charAt(p++)!='"')throw bad();StringBuilder b=new StringBuilder();while(p<s.length()){char c=s.charAt(p++);if(c=='"')return b.toString();if(c<32)throw bad();if(c=='\\'){
        if(p>=s.length())throw bad();c=s.charAt(p++);if(c=='u'){if(p+4>s.length())throw bad();int n=0;for(int i=0;i<4;i++){int d=Character.digit(s.charAt(p++),16);if(d<0)throw bad();n=n*16+d;}b.append((char)n);continue;}
        int i="\"\\/bfnrt".indexOf(c);if(i<0)throw bad();c="\"\\/\b\f\n\r\t".charAt(i);
    }b.append(c);}throw bad();}
    static String write(Object x){StringBuilder b=new StringBuilder();append(b,x);return b.toString();}
    private static void append(StringBuilder b,Object x){
        if(x==null){b.append("null");return;}
        if(x instanceof Number||x instanceof Boolean){b.append(x);return;}
        if(x instanceof Map){boolean first=true;b.append('{');for(Object e:((Map<?,?>)x).entrySet()){
            Map.Entry<?,?> ent=(Map.Entry<?,?>)e;if(!first)b.append(',');first=false;append(b,ent.getKey().toString());b.append(':');append(b,ent.getValue());
        }b.append('}');return;}
        if(x instanceof Iterable){boolean first=true;b.append('[');for(Object item:(Iterable<?>)x){if(!first)b.append(',');first=false;append(b,item);}b.append(']');return;}
        if(!(x instanceof String))throw bad();b.append('"');String s=(String)x;for(int i=0;i<s.length();i++){char c=s.charAt(i);if(c=='"'||c=='\\'){b.append('\\').append(c);}else if(c<32||Character.isSurrogate(c)){b.append(String.format(Locale.ROOT,"\\u%04x",(int)c));}else b.append(c);}b.append('"');
    }
    static Map<String,Object> obj(Object... pairs){Map<String,Object>m=new LinkedHashMap<String,Object>();for(int i=0;i<pairs.length;i+=2)m.put((String)pairs[i],pairs[i+1]);return m;}
    @SuppressWarnings("unchecked") static Map<String,Object> map(Object o){if(!(o instanceof Map))throw bad();return (Map<String,Object>)o;}
    static List<?> list(Object o){if(!(o instanceof List))throw bad();return (List<?>)o;}
    static int integer(Object o,int lo,int hi,String name){if(!(o instanceof Number))throw new IllegalArgumentException(name+" 必须为整数");try{BigDecimal d=new BigDecimal(o.toString());if(d.compareTo(BigDecimal.valueOf(lo))<0||d.compareTo(BigDecimal.valueOf(hi))>0)throw new ArithmeticException();return d.intValueExact();}catch(ArithmeticException e){throw new IllegalArgumentException(name+" 超出范围或不是整数");}}
    static String string(Object o,String name,int limit){if(!(o instanceof String))throw new IllegalArgumentException(name+" 必须为字符串");String s=(String)o;if(s.trim().isEmpty()||s.length()>limit||s.codePoints().anyMatch(c->Character.isISOControl(c)||(c>=0xD800&&c<=0xDFFF)))throw new IllegalArgumentException(name+" 为空或过长或包含控制字符");return s;}
    static void fields(Map<String,Object> m,String... fields){Set<String> ok=new HashSet<String>(Arrays.asList(fields));if(!ok.containsAll(m.keySet()))throw new IllegalArgumentException("存在未支持的作业字段");}
}
