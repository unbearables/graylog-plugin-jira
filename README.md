# Jira Plugin for Graylog

A Graylog event notification plugin for creating [Jira](https://www.atlassian.com/software/jira) issues.

**Required Graylog version:** 7.2.3 and later (Java 21)

| Plugin version | Graylog version |
|----------------|-----------------|
| 3.x            | 7.2.3+          |
| 2.x            | 6.x             |

Installation
------------

[Download the plugin](https://github.com/unbearables/graylog-plugin-jira/releases)
and place the `.jar` file in your Graylog plugin directory. The plugin directory
is the `plugins/` folder relative from your `graylog-server` directory by default
and can be configured in your `graylog.conf` file.

Restart `graylog-server` and you are done.

Usage
-----

#### 1. Create Jira user
Create Jira user, that will be used to create issues - this user will be a reporter of these issues.

#### 2. Create custom field for duplicate issue checks (optional)
Create custom field e.g. `Graylog hash` for easy duplicate issue search.
Remember to enable this custom field in create issue screen, also allow Jira user (from #1) to fill it and view it.
You will need both id of this field (in format `customfield_*`) and name.

#### 3. Create Graylog notification
Create Graylog notification and choose `Jira Notification` as Notification type.

#### 4. Configure Jira Notification
Input your Jira configuration and preferences. Here is a screenshot of configuration example.

#### 5. Create Graylog Event Definitions
Create Graylog Event definition and set Jira Notification you created at #4 as its Notification.

#### 6. Receive notification
An issue like below will be created.

![Jira notification issue](/img/example_issue.png)

Configure duplicate search
--------------------------

Note that this plugin searches for duplicate issue by its description using custom field.

Contribution
------------

1. Fork the repository (https://github.com/unbearables/graylog-plugin-jira/fork)
2. Create your feature branch
3. Commit your changes
4. Rebase your local changes against the main branch
5. Make sure your code can be packaged by `mvn` without any errors
6. Create a new Pull Request

Getting development started
---------------------------

This project is using Maven 3 and requires Java 21. Node.js and `yarn` are downloaded by Maven automatically.

* Clone this repository.
* Clone [graylog2-server](https://github.com/Graylog2/graylog2-server) **next to** this repository and check out
  the tag matching the parent version in `pom.xml` (e.g. `git checkout 7.2.3`). The web interface build of this plugin
  uses it (see `build.config.js`); its web interface dependencies need to be installed and the vendor manifest built
  (`cd graylog2-web-interface && yarn install && yarn webpack --config webpack.vendor.ts`).
* Run `mvn package` to build a JAR file.
* Copy generated JAR file in target directory to your Graylog plugin directory.
* Restart the Graylog.

Inspiration
-----------

Creation of this plugin was inspired by [Graylog plugin teams](https://github.com/hidapple/graylog-plugin-teams) and [Graylog jira alarmcallback](https://github.com/magicdude4eva/graylog-jira-alarmcallback)
