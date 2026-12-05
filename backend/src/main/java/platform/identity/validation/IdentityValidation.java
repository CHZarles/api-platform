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
        return usernameError(username) == null;
    }

    // 返回用户名的具体错误码；合法时返回 null。
    public static String usernameError(String username) {
        if (username == null) {
            return "REQUIRED";
        }
        int[] codePoints = username.codePoints().toArray();
        if (codePoints.length == 0) {
            return "TOO_SHORT";
        }
        if (codePoints.length > 64) {
            return "TOO_LONG";
        }
        // isSpaceChar 包含不换行空格，属于控制字符的空白由下方循环检查。
        if (Character.isSpaceChar(codePoints[0]) || Character.isSpaceChar(codePoints[codePoints.length - 1])) {
            return "INVALID_FORMAT";
        }
        for (int codePoint : codePoints) {
            if (Character.getType(codePoint) == Character.CONTROL) {
                return "INVALID_FORMAT";
            }
        }
        return null;
    }

    // 密码合法需要至少 12 个字符。
    // （按 Unicode 码点计数，所以一个 emoji 算一个字符。）
    public static boolean isValidPassword(String password) {
        if (password == null) {
            return false;
        }
        return password.codePointCount(0, password.length()) >= 12;
    }

    // 登录时密码不能为空；缺少或空字符串都返回 REQUIRED。
    public static String loginPasswordError(String password) {
        if (password == null || password.isEmpty()) {
            return "REQUIRED";
        }
        return null;
    }
}
