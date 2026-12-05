package platform.identity.bootstrap;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

// @Component：Spring 会创建这个类的一个实例。
// ApplicationRunner：应用启动时调用一次 run() 方法，
// 此时 Flyway 已建表、JPA 已校验完毕。
@Component
public class BootstrapRunner implements ApplicationRunner {

    private final BootstrapService bootstrapService;

    public BootstrapRunner(BootstrapService bootstrapService) {
        this.bootstrapService = bootstrapService;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 如果还没有首个管理员，就创建一个。
        // 在这里调用服务（而不是在服务内部自己调自己），
        // 这样 initialize() 上的 @Transactional 才会正确生效。
        bootstrapService.initialize();
    }
}
