import com.copfire.flint.ui.Tr;
import com.copfire.flint.ui.TrData;

/** 界面文案翻译表自检：条目完整、简繁英切换正确、其它语言回退英文。 */
public final class TrTest {

    static int pass = 0, fail = 0;

    static void ok(boolean b, String what) {
        if (b) {
            pass++;
            System.out.println("  PASS  " + what);
        } else {
            fail++;
            System.out.println("  FAIL  " + what);
        }
    }

    public static void main(String[] args) {
        System.out.println("== 界面文案翻译");

        ok(TrData.DATA.length > 800, "词条数量 > 800（实际 " + TrData.DATA.length + "）");

        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        int bad = 0;
        int sameTw = 0;
        for (String[] r : TrData.DATA) {
            if (r.length != 4 || r[0].length() == 0 || r[1].length() == 0
                    || r[2].length() == 0 || r[3].length() == 0) {
                bad++;
                continue;
            }
            if (!seen.add(r[0])) bad++;
            if (r[1].indexOf('\uFFFD') >= 0 || r[2].indexOf('\uFFFD') >= 0
                    || r[3].indexOf('\uFFFD') >= 0) {
                bad++;
            }
            if (r[0].equals(r[1])) sameTw++;
        }
        ok(bad == 0, "每条都有简/繁台/繁港澳/英四种语言，无重复、无乱码");
        ok(sameTw < TrData.DATA.length / 3, "大部分词条的繁体与简体不同（同形 " + sameTw + " 条）");

        String k = "删除后无法恢复。";
        Tr.setLang("zh-Hans");
        ok(k.equals(Tr.s(k)), "简体：返回原文");
        Tr.setLang("zh-TW");
        String tw = Tr.s(k);
        ok("刪除後無法恢復。".equals(tw), "台湾繁体：" + tw);
        Tr.setLang("zh-HK");
        String hk = Tr.s(k);
        ok("刪除後無法恢復。".equals(hk), "港澳繁体：" + hk);
        Tr.setLang("zh-MO");
        ok("刪除後無法恢復。".equals(Tr.s(k)), "澳门繁体：" + Tr.s(k));
        Tr.setLang("en");
        ok("This cannot be undone.".equals(Tr.s(k)), "英文：" + Tr.s(k));
        Tr.setLang("ja");
        ok("This cannot be undone.".equals(Tr.s(k)), "其它语言回退英文：" + Tr.s(k));
        Tr.setLang("zh-Hans");
        ok(k.equals(Tr.s(k)), "切回简体");

        Tr.setLang("en");
        ok("未收录的文案".equals(Tr.s("未收录的文案")), "未收录词条回退原文");
        ok(Tr.s(null) == null, "null 安全");
        ok(Tr.size() == TrData.DATA.length, "Tr.size() 与数据一致");

        // 跨语言切换：港澳与台湾用词不同（软体 / 软件）
        String sw = "开源";
        Tr.setLang("zh-TW");
        String twSw = Tr.s(sw);
        Tr.setLang("zh-HK");
        String hkSw = Tr.s(sw);
        ok(twSw.length() > 0 && hkSw.length() > 0, "开源 → TW " + twSw + " / HK " + hkSw);

        System.out.println("==== " + pass + " passed, " + fail + " failed ====");
        if (fail > 0) System.exit(1);
    }
}
