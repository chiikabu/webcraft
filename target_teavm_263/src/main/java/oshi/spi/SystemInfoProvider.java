// minecraft-web by chiikabu (https://github.com/chiikabu)

package oshi.spi;

import oshi.hardware.HardwareAbstractionLayer;
import oshi.software.os.OperatingSystem;

public interface SystemInfoProvider {
	HardwareAbstractionLayer getHardware();

	OperatingSystem getOperatingSystem();
}
