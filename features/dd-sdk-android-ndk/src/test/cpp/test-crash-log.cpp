/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

#include <string>
#include <unistd.h>
#include "greatest/greatest.h"
#include "datadog-native-lib.h"

using namespace std;

extern std::string serialize_crash_report(int signum,
                                          uint64_t timestamp,
                                          bool foreground,
                                          const char* signal_name,
                                          const char* error_message,
                                          const char* error_stacktrace,
                                          const char* binary_images = nullptr);

TEST test_will_serialise_the_crash_log(void) {
    const char* fake_error_message = "an error message";
    const char* fake_error_stacktrace = "an error stacktrace";
    const int fake_error_signal = 2;
    const uint64_t fake_timestamp = 100;
    const uint64_t fake_app_start_timestamp = 10;
    update_app_start_time_millis(fake_app_start_timestamp);
    const char* fake_signal_name = "a signal name";
    const string serialized_log = serialize_crash_report(fake_error_signal,
                                                         fake_timestamp,
                                                         false,
                                                         fake_signal_name,
                                                         fake_error_message,
                                                         fake_error_stacktrace);
    const string expected_serialised_log = string("{\"signal\":")
            .append(to_string(fake_error_signal))
            .append(",\"timestamp\":")
            .append(to_string(fake_timestamp))
            .append(",\"time_since_app_start_ms\":")
            .append(to_string(fake_timestamp - fake_app_start_timestamp))
            .append(",\"process_id\":")
            .append(to_string(getpid()))
            .append(",\"in_foreground\":false")
            .append(",\"signal_name\":")
            .append("\"")
            .append(fake_signal_name)
            .append("\"")
            .append(",\"message\":")
            .append("\"")
            .append(fake_error_message)
            .append("\"")
            .append(",\"stacktrace\":")
            .append("\"")
            .append(fake_error_stacktrace)
            .append("\"")
            .append("}");

    ASSERT_STR_EQ(serialized_log.c_str(), expected_serialised_log.c_str());
    const string foreground = serialize_crash_report(fake_error_signal, fake_timestamp, true,
                                                      fake_signal_name, fake_error_message, fake_error_stacktrace);
    ASSERT(foreground.find("\"in_foreground\":true") != string::npos);
    const char* images = R"([{"name":"libapp.so","uuid":"00112233445566778899aabbccddeeff","is_system":false}])";
    const string with_images = serialize_crash_report(fake_error_signal, fake_timestamp, false,
                                                       fake_signal_name, fake_error_message, fake_error_stacktrace,
                                                       images);
    ASSERT_EQ(expected_serialised_log.substr(0, expected_serialised_log.size() - 1) +
              ",\"binary_images\":" + images + "}", with_images);
    PASS();
}

SUITE (crash_log) {
    RUN_TEST(test_will_serialise_the_crash_log);
}

