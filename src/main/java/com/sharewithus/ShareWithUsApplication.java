package com.sharewithus;

import com.sharewithus.ui.MainApp;
import javafx.application.Application;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class ShareWithUsApplication {

    public static void main(String[] args) {
        MainApp.setLaunchArgs(args);
        Application.launch(MainApp.class, args);
    }
}
