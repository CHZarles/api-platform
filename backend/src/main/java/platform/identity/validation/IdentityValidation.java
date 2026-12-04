package platform.identity.validation;

// 用户名和密码的公共规则。
// 首个管理员和普通用户使用同一套规则。
public final class IdentityValidation {

    // 这个类只放静态工具方法，所以不应该被实例化。
    private IdentityValidation() {
    }

    // 用户名合法需要满足：
    //   - 非空，
    //   - 最多 64 个字符（按 Unicode 码点计数），
    //   - 开头和结尾不能是空白字符，
    //   - 任何位置都不能有控制字符。
    public static boolean isValidUsername(String username) {
        if (username == null || username.isEmpty()) {
            return false;
        }
        int[] codePoints = username.codePoints().toArray();
        if (codePoints.length > 64) {
            return false;
        }
        if (Character.isWhitespace(codePoints[0]) || Character.isWhitespace(codePoints[codePoints.length - 1])) {
            return false;
        }
        for (int codePoint : codePoints) {
            if (Character.getType(codePoint) == Character.CONTROL) {
                return false;
            }
        }
        return true;
    }

    // 密码合法需要至少 12 个字符。
    // （按 Unicode 码点计数，所以一个 emoji 算一个字符。）
    public static boolean isValidPassword(String password) {
        if (password == null) {
            return false;
        }
        return password.codePointCount(0, password.length()) >= 12;
    }
}
