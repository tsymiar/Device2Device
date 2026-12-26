#ifndef DEVICE2DEVICE_TIMESTAMP_H
#define DEVICE2DEVICE_TIMESTAMP_H

class TimeStamp {
private:
    TimeStamp() {};

    ~TimeStamp() {};
public:
    static unsigned long long BootTime();

    static unsigned long long AbsoluteTime();
};

#endif //DEVICE2DEVICE_TIMESTAMP_H
