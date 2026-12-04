# ============================================================
# 电动仪表 · release 混淆规则（R8）
#
# 目标：彻底混淆 —— 不保留源文件名、不保留行号。
# 代价：线上崩溃栈只有 a.b.c 这种名字，必须用下面这份文件还原：
#   app/build/outputs/mapping/release/mapping.txt
# 每次发版请把 mapping.txt 随安装包一起存档，否则崩溃栈永远解不开。
#
# 说明：本工程刻意不使用 AGP 默认的 proguard-android-optimize.txt，
# 因为它会把 SourceFile / LineNumberTable 保住，和"彻底混淆"的目标相反。
# ============================================================

# ---------- 1. 调试属性 ----------
# 不写 -keepattributes SourceFile,LineNumberTable，这两个属性就会被删掉。
# 只保留运行期真正有人读的属性：注解（三方库按注解找类/方法）与泛型签名。
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations
-keepattributes RuntimeInvisibleAnnotations,RuntimeInvisibleParameterAnnotations
-keepattributes AnnotationDefault,Signature,InnerClasses,EnclosingMethod

# ---------- 2. XML 里按类名实例化的自定义 View ----------
# 布局文件里写的是全类名，inflate 时靠反射拿构造器；类名被改掉就崩在 setContentView。
-keep class top.g2022cyk.gnssscreen.** extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# ---------- 3. 属性动画用到的 setter / getter ----------
-keepclassmembers public class * extends android.view.View {
    void set*(***);
    *** get*();
}

# ---------- 4. 枚举 ----------
# values() / valueOf(String) 会被系统按名字调用，混淆后必须保留这两个成员。
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ---------- 5. Parcelable ----------
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
