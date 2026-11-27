package tech.wetech.admin3.common;

/**
 * 加密 PDF 需要打开密码。
 *
 * <p>同步入口直接以业务错误提示用户；异步入口（分片 / import-binary / import-url）在任务里
 * 转成稳定的错误码（PASSWORD_REQUIRED / PASSWORD_INVALID），小程序据此弹出密码层并带密码重传，
 * 不再依赖文案匹配。
 */
public class PasswordRequiredException extends BusinessException {

  /** true 表示用户提供了密码但密码错误，可原地重新输入 */
  private final boolean invalidPassword;

  public PasswordRequiredException(boolean invalidPassword, String message) {
    super(CommonResultStatus.FAIL, message);
    this.invalidPassword = invalidPassword;
  }

  public boolean isInvalidPassword() {
    return invalidPassword;
  }
}
