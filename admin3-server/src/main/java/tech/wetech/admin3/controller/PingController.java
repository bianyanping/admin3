package tech.wetech.admin3.controller;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 健康检查接口，供云开发 AnyService 探活使用。
 *
 * <p>免鉴权（在 {@code WebMvcConfiguration} 中已放行 {@code /ping}），
 * 不查库、不依赖会话，直接返回纯文本 {@code ok}。
 */
@RestController
public class PingController {

  @GetMapping(value = "/ping", produces = MediaType.TEXT_PLAIN_VALUE)
  public ResponseEntity<String> ping() {
    return ResponseEntity.ok("ok");
  }
}
